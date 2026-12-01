#!/usr/bin/env python3
"""Offline deterministic builder, 16KB-aligner, Play Store AAB packager, and v1/v2/v3 signer for standalone vroot-app (com.vroot.app).

- Compiles against Android 16 (API 36) SDK (targetSdkVersion=36, compileSdkVersion=36)
- Zero Termux bootstrap (drops 29.4 MB libtermux-bootstrap.so)
- Zero non-SDK hidden API bypasses (strips org/lsposed/hiddenapibypass/** from DEX)
- Zero dangling resources (replaces dead Termux plugin XMLs with clean empty compiled stubs)
- Embeds 16KB-aligned libvroot.so in lib/arm64-v8a/ (apk_data_file)
- Outputs both build/vroot-app.apk (16KB zipaligned, v1/v2/v3 signed) and build/vroot-app.aab (Play Store App Bundle, PAGE_ALIGNMENT_16K, bundletool validated)
"""
import collections
import glob
import hashlib
import json
import math
import os
import re
import shutil
import struct
import subprocess
import zipfile
import zlib

TOOLS = os.environ.get("VROOT_BUILD_TOOLS", "/opt/termux-build-tools")
ANDROID_JAR = os.environ.get(
    "VROOT_ANDROID_JAR",
    f"{TOOLS}/android-36.jar" if os.path.isfile(f"{TOOLS}/android-36.jar") else f"{TOOLS}/android.jar",
)
AAPT2_BIN = os.environ.get(
    "VROOT_AAPT2",
    f"{TOOLS}/bin-36/aapt2" if os.path.isfile(f"{TOOLS}/bin-36/aapt2") else "aapt2",
)
ZIPALIGN_BIN = os.environ.get(
    "VROOT_ZIPALIGN",
    f"{TOOLS}/bin-36/zipalign" if os.path.isfile(f"{TOOLS}/bin-36/zipalign") else "zipalign",
)
BUNDLETOOL_JAR = os.environ.get("VROOT_BUNDLETOOL", f"{TOOLS}/bundletool-all.jar")

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CACHE = os.path.join(REPO, "build", ".tool-cache")
WORK = os.environ.get("VROOT_BUILD_WORK", "/tmp/vroot-apk-work")
VROOT_C_REPO = os.environ.get("VROOT_C_REPO", os.path.join(os.path.dirname(REPO), "vroot"))
BASE_APK = os.environ.get("VROOT_BASE_APK", "/root/migration/termux-custom-arm64-v8a.apk")
SIGNING_DIR = os.path.join(REPO, "signing")
RELEASE_KEYSTORE = os.path.join(SIGNING_DIR, "vroot-release.jks")
RELEASE_PASS_FILE = os.path.join(SIGNING_DIR, "vroot-release.pass")
DEV_KEYSTORE = os.path.join(SIGNING_DIR, "vroot-dev.jks")
KEY_ALIAS = os.environ.get("VROOT_KEY_ALIAS", "vroot")
OUT_APK = os.path.join(REPO, "build", "vroot-app.apk")
OUT_AAB = os.path.join(REPO, "build", "vroot-app.aab")


def resolve_signing_credentials() -> tuple[str, str]:
    env_ks = os.environ.get("VROOT_KEYSTORE")
    env_pw = os.environ.get("VROOT_KEY_PASS")
    if env_ks and env_pw:
        return env_ks, env_pw
    if os.path.isfile(RELEASE_KEYSTORE):
        if env_pw:
            return RELEASE_KEYSTORE, env_pw
        if os.path.isfile(RELEASE_PASS_FILE):
            pw = open(RELEASE_PASS_FILE, "r", encoding="utf-8").read().strip()
            if pw:
                return RELEASE_KEYSTORE, pw
    return DEV_KEYSTORE, (env_pw or "vroot_dev_keystore")


KEYSTORE, KEY_PASS = resolve_signing_credentials()


def is_stripped_from_base_dex(internal_name: str) -> bool:
    """Replace 100% of com/termux/** from fresh source AND strip org/lsposed/** hiddenapi bypass."""
    return internal_name.startswith("com/termux/") or internal_name.startswith("org/lsposed/")


def is_stripped_root_junk(fn: str) -> bool:
    """Drop unused source/debug files left inside legacy base APK."""
    if fn.startswith("javax/annotation/") and fn.endswith(".java"):
        return True
    if fn == "DebugProbesKt.bin":
        return True
    return False


def ensure_keystore():
    os.makedirs(SIGNING_DIR, exist_ok=True)
    if os.path.isfile(KEYSTORE):
        return
    subprocess.run(
        [
            "keytool", "-genkeypair", "-v",
            "-keystore", KEYSTORE,
            "-storepass", KEY_PASS,
            "-keypass", KEY_PASS,
            "-alias", KEY_ALIAS,
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "10000",
            "-dname", "CN=vroot, OU=Runtime, O=vroot, L=Local, ST=NA, C=US",
        ],
        check=True,
    )


def ensure_cache():
    filtered_jar = f"{CACHE}/filtered-base-classes.jar"
    drawer_jar = f"{CACHE}/drawerlayout-classes.jar"
    gen_dir = f"{CACHE}/gen"
    stubs_dir = f"{CACHE}/ann-stubs"
    res_map_file = f"{CACHE}/res-map.txt"

    os.makedirs(CACHE, exist_ok=True)
    if (
        os.path.exists(filtered_jar)
        and os.path.exists(drawer_jar)
        and os.path.exists(f"{gen_dir}/com/termux/R.java")
        and os.path.exists(f"{stubs_dir}/javax/annotation/Nullable.java")
        and os.path.exists(res_map_file)
    ):
        res_map = {}
        for line in open(res_map_file, "r"):
            k, v = line.strip().split("=", 1)
            res_map[k] = v
        return filtered_jar, drawer_jar, gen_dir, stubs_dir, res_map

    print("[cache] Extracting third-party AndroidX classes & resource IDs...")
    tmp_cache = f"{WORK}/cache-init"
    os.makedirs(tmp_cache, exist_ok=True)

    with zipfile.ZipFile(BASE_APK, "r") as zf:
        zf.extract("classes.dex", tmp_cache)

    raw_jar = f"{tmp_cache}/base-classes.jar"
    subprocess.run(
        [
            "java", "-cp", f"{TOOLS}/d2j/*",
            "com.googlecode.dex2jar.tools.Dex2jarCmd",
            "--force", "-o", raw_jar,
            f"{tmp_cache}/classes.dex",
        ],
        check=True,
    )

    with zipfile.ZipFile(raw_jar, "r") as zin, zipfile.ZipFile(filtered_jar, "w") as zout:
        for item in zin.infolist():
            if item.filename.endswith(".class") and is_stripped_from_base_dex(item.filename[:-6]):
                continue
            zout.writestr(item, zin.read(item.filename))

    with zipfile.ZipFile(f"{TOOLS}/drawerlayout.aar", "r") as zaar:
        with open(drawer_jar, "wb") as fout:
            fout.write(zaar.read("classes.jar"))

    dump_out = subprocess.check_output([AAPT2_BIN, "dump", "resources", BASE_APK], text=True)
    res_by_type = collections.defaultdict(dict)
    res_map = {}
    for line in dump_out.splitlines():
        m = re.match(r"^\s*resource\s+(0x[0-9a-fA-F]+)\s+([a-zA-Z0-9_]+)/([^\s]+)$", line)
        if m:
            res_id, rtype, rname = m.groups()
            res_map[f"{rtype}/{rname}"] = res_id
            res_by_type[rtype][re.sub(r"[^a-zA-Z0-9_]", "_", rname)] = res_id

    with open(res_map_file, "w") as f:
        for k, v in sorted(res_map.items()):
            f.write(f"{k}={v}\n")

    for pkg in ("com.termux", "com.termux.shared", "com.termux.view"):
        pkg_dir = os.path.join(gen_dir, *pkg.split("."))
        os.makedirs(pkg_dir, exist_ok=True)
        with open(os.path.join(pkg_dir, "R.java"), "w") as f:
            f.write(f"package {pkg};\npublic final class R {{\n")
            for rtype, entries in sorted(res_by_type.items()):
                f.write(f"    public static final class {rtype} {{\n")
                for jname, rid in sorted(entries.items()):
                    f.write(f"        public static final int {jname} = {rid};\n")
                f.write("    }\n")
            f.write("}\n")

    os.makedirs(f"{stubs_dir}/org/jetbrains/annotations", exist_ok=True)
    os.makedirs(f"{stubs_dir}/javax/annotation", exist_ok=True)
    with open(f"{stubs_dir}/org/jetbrains/annotations/NotNull.java", "w") as f:
        f.write("package org.jetbrains.annotations;\npublic @interface NotNull {}\n")
    with open(f"{stubs_dir}/javax/annotation/Nullable.java", "w") as f:
        f.write("package javax.annotation;\npublic @interface Nullable {}\n")

    return filtered_jar, drawer_jar, gen_dir, stubs_dir, res_map


def strip_replaced_class_defs(raw_dex: bytes) -> bytes:
    dex = bytearray(raw_dex)
    string_ids_size, string_ids_off = struct.unpack_from("<II", dex, 0x38)
    type_ids_size, type_ids_off = struct.unpack_from("<II", dex, 0x40)
    class_defs_size, class_defs_off = struct.unpack_from("<II", dex, 0x60)

    def read_uleb128(pos):
        result = 0
        shift = 0
        while True:
            b = dex[pos]
            pos += 1
            result |= (b & 0x7F) << shift
            if (b & 0x80) == 0:
                return result, pos
            shift += 7

    def get_type_descriptor(type_idx: int) -> str:
        (str_idx,) = struct.unpack_from("<I", dex, type_ids_off + type_idx * 4)
        (str_data_off,) = struct.unpack_from("<I", dex, string_ids_off + str_idx * 4)
        _, pos = read_uleb128(str_data_off)
        end = dex.index(0, pos)
        return dex[pos:end].decode("utf-8", errors="replace")

    kept_defs = bytearray()
    removed_count = 0
    for i in range(class_defs_size):
        entry_off = class_defs_off + i * 32
        entry = dex[entry_off : entry_off + 32]
        (class_idx,) = struct.unpack_from("<I", entry, 0)
        desc = get_type_descriptor(class_idx)
        iname = desc[1:-1] if (desc.startswith("L") and desc.endswith(";")) else desc
        if is_stripped_from_base_dex(iname):
            removed_count += 1
        else:
            kept_defs.extend(entry)

    new_class_defs_size = class_defs_size - removed_count
    print(f"    Stripped {removed_count} base class_defs (incl. hiddenapibypass); kept {new_class_defs_size} AndroidX/lib defs.")
    struct.pack_into("<I", dex, 0x60, new_class_defs_size)
    (map_off,) = struct.unpack_from("<I", dex, 0x34)
    (map_list_size,) = struct.unpack_from("<I", dex, map_off)
    for m_idx in range(map_list_size):
        m_item_off = map_off + 4 + m_idx * 12
        m_type, _, _, _ = struct.unpack_from("<HHII", dex, m_item_off)
        if m_type == 0x0006:
            struct.pack_into("<I", dex, m_item_off + 4, new_class_defs_size)
    dex[class_defs_off : class_defs_off + len(kept_defs)] = kept_defs
    dex[class_defs_off + len(kept_defs) : class_defs_off + class_defs_size * 32] = b"\x00" * (removed_count * 32)
    dex[12:32] = hashlib.sha1(dex[32:]).digest()
    struct.pack_into("<I", dex, 8, zlib.adler32(dex[12:]) & 0xFFFFFFFF)
    return bytes(dex)


def compile_empty_xml_stub(work_dir: str) -> bytes:
    """Compile a minimal valid empty XML resource stub so resources.arsc has zero dangling file refs."""
    stub_res = os.path.join(work_dir, "stub-res")
    os.makedirs(f"{stub_res}/xml", exist_ok=True)
    with open(f"{stub_res}/xml/empty.xml", "w", encoding="utf-8") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n<PreferenceScreen/>\n')
    flat = os.path.join(work_dir, "stub-empty.flata")
    subprocess.run([AAPT2_BIN, "compile", f"{stub_res}/xml/empty.xml", "-o", flat], check=True)
    stub_manifest = os.path.join(work_dir, "StubManifest.xml")
    with open(stub_manifest, "w", encoding="utf-8") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.vroot.stub"/>\n')
    stub_apk = os.path.join(work_dir, "stub-empty.apk")
    subprocess.run(
        [AAPT2_BIN, "link", "-I", ANDROID_JAR, "--manifest", stub_manifest, flat, "-o", stub_apk],
        check=True,
    )
    with zipfile.ZipFile(stub_apk, "r") as zf:
        return zf.read("res/xml/empty.xml")


def compile_clean_manifest(manifest_xml_path: str, work_dir: str) -> bytes:
    """Compile source AndroidManifest.xml natively via aapt2 36 + android-36.jar (compileSdk=36, targetSdk=36)."""
    text = open(manifest_xml_path, "r", encoding="utf-8").read()
    staged_xml = re.sub(r'package="com\.vroot\.app"', 'package="com.termux"', text, count=1)

    resolved_manifest = f"{work_dir}/AndroidManifest.staged.xml"
    with open(resolved_manifest, "w", encoding="utf-8") as f:
        f.write(staged_xml)

    manifest_apk = f"{work_dir}/manifest-only.apk"
    subprocess.run(
        [
            AAPT2_BIN, "link",
            "-I", ANDROID_JAR,
            "-I", BASE_APK,
            "--rename-manifest-package", "com.vroot.app",
            "--manifest", resolved_manifest,
            "-o", manifest_apk,
        ],
        check=True,
    )
    with zipfile.ZipFile(manifest_apk, "r") as zf:
        raw_axml = bytearray(zf.read("AndroidManifest.xml"))

    sp_type, _, sp_size = struct.unpack_from("<HHI", raw_axml, 8)
    assert sp_type == 0x0001, "Expected RES_STRING_POOL_TYPE at offset 8"

    pos = 8 + sp_size
    while pos < len(raw_axml):
        ctype, cheader_size, csize = struct.unpack_from("<HHI", raw_axml, pos)
        if ctype == 0x0102:  # RES_XML_START_ELEMENT_TYPE
            attr_ext_off = pos + cheader_size
            attr_start, attr_size, attr_count = struct.unpack_from("<HHH", raw_axml, attr_ext_off + 8)
            attrs_base = attr_ext_off + attr_start
            for i in range(attr_count):
                aoff = attrs_base + i * attr_size
                _, _, _, _, _, tv_type, tv_data = struct.unpack_from("<IIIHBBI", raw_axml, aoff)
                # Remap shared-lib package 0x02...... references back to app package 0x7f......
                if tv_type == 0x01 and (tv_data >> 24) == 0x02:
                    struct.pack_into("<I", raw_axml, aoff + 16, (tv_data & 0x00FFFFFF) | 0x7F000000)
        pos += csize

    return bytes(raw_axml)


def render_vroot_icon_png(size: int, round_mask: bool = False) -> bytes:
    """Render crisp anti-aliased dark-teal >_ squircle/circle PNG icon in pure Python."""
    bg_r, bg_g, bg_b = 0x0B, 0x13, 0x17
    ch_r, ch_g, ch_b = 0x5E, 0xEA, 0xD4
    us_r, us_g, us_b = 0xF0, 0xFD, 0xFA

    def dist_to_seg(px, py, x1, y1, x2, y2):
        dx, dy = x2 - x1, y2 - y1
        t = max(0.0, min(1.0, ((px - x1) * dx + (py - y1) * dy) / (dx * dx + dy * dy)))
        cx, cy = x1 + t * dx, y1 + t * dy
        return math.hypot(px - cx, py - cy)

    rows = []
    scale = 108.0 / size
    half = size * 0.5
    radius = size * (0.46 if round_mask else 0.22)
    box_half = size * 0.44

    for y in range(size):
        row = bytearray([0])
        cy = y + 0.5
        uy = cy * scale
        for x in range(size):
            cx = x + 0.5
            ux = cx * scale

            if round_mask:
                sd = math.hypot(cx - half, cy - half) - radius
            else:
                qx = abs(cx - half) - (box_half - radius)
                qy = abs(cy - half) - (box_half - radius)
                sd = math.hypot(max(qx, 0.0), max(qy, 0.0)) + min(max(qx, qy), 0.0) - radius

            alpha = max(0.0, min(1.0, 0.5 - sd))
            if alpha <= 0.0:
                row.extend((0, 0, 0, 0))
                continue

            r, g, b = bg_r, bg_g, bg_b
            d_chev = min(
                dist_to_seg(ux, uy, 28.0, 37.0, 48.0, 54.0),
                dist_to_seg(ux, uy, 48.0, 54.0, 28.0, 71.0),
            )
            chev_cov = max(0.0, min(1.0, (5.0 - d_chev) / max(scale, 0.8)))
            if chev_cov > 0.0:
                r = int(round(r + (ch_r - r) * chev_cov))
                g = int(round(g + (ch_g - g) * chev_cov))
                b = int(round(b + (ch_b - b) * chev_cov))

            dx_u = max(54.0 - ux, 0.0, ux - 81.0)
            dy_u = max(65.0 - uy, 0.0, uy - 74.0)
            d_us = math.hypot(dx_u, dy_u)
            us_cov = max(0.0, min(1.0, (1.2 - d_us) / max(scale, 0.8)))
            if us_cov > 0.0:
                r = int(round(r + (us_r - r) * us_cov))
                g = int(round(g + (us_g - g) * us_cov))
                b = int(round(b + (us_b - b) * us_cov))

            row.extend((r, g, b, int(round(alpha * 255))))
        rows.append(bytes(row))

    raw = b"".join(rows)

    def chunk(tag: bytes, payload: bytes) -> bytes:
        return struct.pack(">I", len(payload)) + tag + payload + struct.pack(">I", zlib.crc32(tag + payload) & 0xFFFFFFFF)

    ihdr = struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b"")


def align_apk_16kb(in_zip: str, out_zip: str):
    """Align .so entries to 16384 bytes (ZIP_STORED) and other stored entries to 4 bytes."""
    with zipfile.ZipFile(in_zip, "r") as zin, zipfile.ZipFile(out_zip, "w") as zout:
        for item in zin.infolist():
            data = zin.read(item.filename)
            zi = zipfile.ZipInfo(item.filename, date_time=item.date_time)
            zi.external_attr = item.external_attr
            if item.filename.endswith(".so"):
                zi.compress_type = zipfile.ZIP_STORED
                pos = zout.fp.tell()
                fn_len = len(item.filename.encode("utf-8"))
                pad = (16384 - ((pos + 30 + fn_len) % 16384)) % 16384
                if pad:
                    zi.extra = b"\x00" * pad
                zout.writestr(zi, data, compress_type=zipfile.ZIP_STORED)
            else:
                zi.compress_type = item.compress_type
                if item.compress_type == zipfile.ZIP_STORED:
                    pos = zout.fp.tell()
                    fn_len = len(item.filename.encode("utf-8"))
                    pad = (4 - ((pos + 30 + fn_len) % 4)) % 4
                    if pad:
                        zi.extra = b"\x00" * pad
                zout.writestr(zi, data, compress_type=item.compress_type)


def tint_adaptive_foreground_axml(raw_axml: bytes, chevron_argb: int = 0xFF5EEAD4) -> bytes:
    """Tint the first vector <path> (chevron) fillColor (0x01010404) in drawable/ic_foreground AXML."""
    axml = bytearray(raw_axml)
    sp_type, _, sp_size = struct.unpack_from("<HHI", axml, 8)
    if sp_type != 0x0001:
        return raw_axml
    fill_attr_idx = None
    pos = 8 + sp_size
    while pos < len(axml):
        ctype, cheader_size, csize = struct.unpack_from("<HHI", axml, pos)
        if ctype == 0x0180:
            count = (csize - cheader_size) // 4
            for idx in range(count):
                (res_id,) = struct.unpack_from("<I", axml, pos + cheader_size + idx * 4)
                if res_id == 0x01010404:  # android.R.attr.fillColor
                    fill_attr_idx = idx
                    break
        elif ctype == 0x0102 and fill_attr_idx is not None:
            attr_ext_off = pos + cheader_size
            attr_start, attr_size, attr_count = struct.unpack_from("<HHH", axml, attr_ext_off + 8)
            attrs_base = attr_ext_off + attr_start
            for i in range(attr_count):
                aoff = attrs_base + i * attr_size
                _, name_i, _, _, _, tv_type, tv_data = struct.unpack_from("<IIIHBBI", axml, aoff)
                if name_i == fill_attr_idx and tv_type in (0x1C, 0x1D) and tv_data == 0xFFFFFFFF:
                    struct.pack_into("<I", axml, aoff + 16, chevron_argb)
                    return bytes(axml)
        pos += csize
    return bytes(axml)


def find_replaceable_entries(apk_path: str) -> tuple[set[str], set[str], set[str], set[str], set[str]]:
    """Find mipmap PNGs, ic_foreground XML, legacy banner PNG, and dead Termux plugin XMLs in BASE_APK."""
    badging = subprocess.check_output([AAPT2_BIN, "dump", "badging", apk_path], text=True)
    square_pngs = set()
    round_pngs = set()
    fg_xmls = set()
    dead_xmls = set()
    banner_pngs = set()
    dead_res_names = {
        "xml/root_preferences",
        "xml/shortcuts",
        "xml/termux_api_debugging_preferences",
        "xml/termux_api_preferences",
        "xml/termux_float_debugging_preferences",
        "xml/termux_float_preferences",
        "xml/termux_tasker_debugging_preferences",
        "xml/termux_tasker_preferences",
        "xml/termux_widget_debugging_preferences",
        "xml/termux_widget_preferences",
    }
    for m in re.finditer(r"application-icon-\d+:'([^']+)'", badging):
        p = m.group(1)
        if p.endswith(".png"):
            square_pngs.add(p)
    res_dump = subprocess.check_output([AAPT2_BIN, "dump", "resources", apk_path], text=True)
    cur_res = None
    for line in res_dump.splitlines():
        rm = re.match(r"^\s*resource\s+0x[0-9a-fA-F]+\s+(\S+)$", line)
        if rm:
            rname = rm.group(1)
            if rname in ("mipmap/ic_launcher", "mipmap/ic_launcher_round", "drawable/ic_foreground", "drawable/banner") or rname in dead_res_names:
                cur_res = rname
            else:
                cur_res = None
            continue
        if cur_res and "(file)" in line:
            fm = re.search(r"\(file\)\s+(\S+)", line)
            if fm:
                fpath = fm.group(1)
                if cur_res in dead_res_names:
                    dead_xmls.add(fpath)
                elif cur_res == "drawable/banner" and fpath.endswith(".png"):
                    banner_pngs.add(fpath)
                elif fpath.endswith(".png"):
                    if cur_res.endswith("_round"):
                        round_pngs.add(fpath)
                    else:
                        square_pngs.add(fpath)
                elif cur_res == "drawable/ic_foreground" and fpath.endswith(".xml"):
                    fg_xmls.add(fpath)
    return square_pngs, round_pngs, fg_xmls, dead_xmls, banner_pngs


def build_and_validate_aab(unsigned_apk: str, work_dir: str):
    """Build Play Store App Bundle (.aab) with PAGE_ALIGNMENT_16K, validate with bundletool, and v1 JAR-sign."""
    if not os.path.isfile(BUNDLETOOL_JAR):
        if os.environ.get("VROOT_REQUIRE_AAB", "0") == "1":
            raise FileNotFoundError(f"bundletool is required (VROOT_REQUIRE_AAB=1) but missing at {BUNDLETOOL_JAR}")
        print(f"    [skip AAB] bundletool not found at {BUNDLETOOL_JAR}")
        return

    proto_apk = os.path.join(work_dir, "vroot-proto.apk")
    subprocess.run(
        [AAPT2_BIN, "convert", "--output-format", "proto", "-o", proto_apk, unsigned_apk],
        check=True,
    )

    base_zip = os.path.join(work_dir, "base.zip")
    with zipfile.ZipFile(proto_apk, "r") as pin, zipfile.ZipFile(base_zip, "w") as bzip:
        for info in pin.infolist():
            fn = info.filename
            if fn.startswith("META-INF/"):
                continue
            if fn == "AndroidManifest.xml":
                dst = "manifest/AndroidManifest.xml"
            elif fn == "resources.pb":
                dst = "resources.pb"
            elif fn.endswith(".dex") and "/" not in fn:
                dst = "dex/" + fn
            elif fn.startswith(("res/", "assets/", "lib/")):
                dst = fn
            else:
                dst = "root/" + fn
            zi = zipfile.ZipInfo(dst, date_time=(1981, 1, 1, 1, 1, 0))
            ct = zipfile.ZIP_STORED if dst.endswith((".tar.zst", ".zip")) else zipfile.ZIP_DEFLATED
            zi.compress_type = ct
            bzip.writestr(zi, pin.read(fn), compress_type=ct)

    cfg_path = os.path.join(work_dir, "BundleConfig.json")
    with open(cfg_path, "w", encoding="utf-8") as cf:
        json.dump(
            {
                "optimizations": {
                    "splitsConfig": {
                        "splitDimension": [
                            {"value": "ABI"},
                            {"value": "SCREEN_DENSITY"},
                            {"value": "LANGUAGE"},
                        ]
                    },
                    "uncompressNativeLibraries": {
                        "enabled": False,
                        "alignment": "PAGE_ALIGNMENT_16K",
                    },
                },
                "compression": {
                    "uncompressedGlob": ["assets/*.tar.zst", "assets/*.zip"],
                },
            },
            cf,
        )

    unsigned_aab = os.path.join(work_dir, "vroot-unsigned.aab")
    signed_aab = os.path.join(work_dir, "vroot-signed.aab")
    subprocess.run(
        [
            "java", "-jar", BUNDLETOOL_JAR, "build-bundle",
            f"--modules={base_zip}",
            f"--output={unsigned_aab}",
            f"--config={cfg_path}",
        ],
        check=True,
    )

    # Validate structural compliance via bundletool
    subprocess.run(
        ["java", "-jar", BUNDLETOOL_JAR, "validate", f"--bundle={unsigned_aab}"],
        check=True,
        stdout=subprocess.DEVNULL,
    )

    # Sign AAB using standard JAR (v1) signature (compatible with Play Console upload key)
    subprocess.run(
        [
            "java", "-cp", f"{TOOLS}/apksigner-root/usr/share/java/*",
            "com.android.apksigner.ApkSignerTool",
            "sign",
            "--ks", KEYSTORE,
            "--ks-pass", f"pass:{KEY_PASS}",
            "--ks-key-alias", KEY_ALIAS,
            "--key-pass", f"pass:{KEY_PASS}",
            "--min-sdk-version", "24",
            "--v1-signing-enabled", "true",
            "--v2-signing-enabled", "false",
            "--v3-signing-enabled", "false",
            "--v4-signing-enabled", "false",
            "--out", signed_aab,
            unsigned_aab,
        ],
        check=True,
    )

    # Re-validate signed AAB via bundletool
    subprocess.run(
        ["java", "-jar", BUNDLETOOL_JAR, "validate", f"--bundle={signed_aab}"],
        check=True,
        stdout=subprocess.DEVNULL,
    )
    cfg_dump = subprocess.check_output(
        ["java", "-jar", BUNDLETOOL_JAR, "dump", "config", f"--bundle={signed_aab}"],
        text=True,
    )
    assert "PAGE_ALIGNMENT_16K" in cfg_dump, f"Expected PAGE_ALIGNMENT_16K in AAB config:\n{cfg_dump}"

    os.makedirs(os.path.dirname(OUT_AAB), exist_ok=True)
    shutil.copy2(signed_aab, f"{OUT_AAB}.tmp")
    os.replace(f"{OUT_AAB}.tmp", OUT_AAB)
    aab_mb = os.path.getsize(OUT_AAB) / (1024 * 1024)
    aab_sha = hashlib.sha256(open(OUT_AAB, "rb").read()).hexdigest()
    print(f"    [AAB OK] {OUT_AAB} ({os.path.getsize(OUT_AAB):,} bytes / {aab_mb:.2f} MiB, SHA256={aab_sha[:16]}...)")


def main():
    shutil.rmtree(WORK, ignore_errors=True)
    os.makedirs(WORK, exist_ok=True)
    os.makedirs(f"{WORK}/compile-out", exist_ok=True)
    os.makedirs(f"{WORK}/patch-dex", exist_ok=True)
    os.makedirs(f"{WORK}/final-dex", exist_ok=True)

    try:
        print("[1/8] Building latest vroot C binary & rescue-rootfs.zip...")
        subprocess.run(["make", "-C", VROOT_C_REPO], check=True)
        subprocess.run(["python3", f"{REPO}/scripts/build_rescue_zip.py"], check=True)
        ensure_keystore()

        print("[2/8] Preparing offline AndroidX classpath & resource ID map...")
        filtered_jar, drawer_jar, gen_dir, stubs_dir, _ = ensure_cache()

        print(f"[3/8] Compiling all 4 vroot-app Java modules with ECJ (-1.8, SDK={os.path.basename(ANDROID_JAR)})...")
        srcs = glob.glob(f"{gen_dir}/**/*.java", recursive=True)
        srcs += glob.glob(f"{stubs_dir}/**/*.java", recursive=True)
        for mod in ("terminal-emulator", "terminal-view", "termux-shared", "app"):
            srcs += glob.glob(f"{REPO}/{mod}/src/main/java/**/*.java", recursive=True)

        subprocess.run(
            [
                "java", "-jar", "/usr/share/java/eclipse-jdt-core-compiler-batch.jar",
                "-1.8", "-encoding", "UTF-8", "-nowarn",
                "-classpath", f"{ANDROID_JAR}:{TOOLS}/annotation-1.3.0.jar:{drawer_jar}:{filtered_jar}",
                "-d", f"{WORK}/compile-out",
            ] + sorted(srcs),
            check=True,
        )

        for extra_cls in (
            glob.glob(f"{WORK}/compile-out/**/R.class", recursive=True)
            + glob.glob(f"{WORK}/compile-out/**/R$*.class", recursive=True)
            + glob.glob(f"{WORK}/compile-out/org/jetbrains/**/*.class", recursive=True)
            + glob.glob(f"{WORK}/compile-out/javax/annotation/**/*.class", recursive=True)
        ):
            os.remove(extra_cls)

        compiled_classes = sorted(glob.glob(f"{WORK}/compile-out/**/*.class", recursive=True))
        print(f"    Compiled {len(compiled_classes)} .class files cleanly.")

        print("[4/8] Converting .class -> DEX and merging (with hiddenapibypass stripped)...")
        subprocess.run(
            [
                "java", "-cp", f"{TOOLS}/r8.jar",
                "com.android.tools.r8.D8",
                "--release", "--min-api", "34",
                "--lib", ANDROID_JAR,
                "--classpath", filtered_jar,
                "--output", f"{WORK}/patch-dex",
            ] + compiled_classes,
            check=True,
        )

        with zipfile.ZipFile(BASE_APK, "r") as zbase:
            raw_dex = zbase.read("classes.dex")

        rest_dex_path = f"{WORK}/rest.dex"
        with open(rest_dex_path, "wb") as f:
            f.write(strip_replaced_class_defs(raw_dex))

        subprocess.run(
            [
                "java", "-cp", f"{TOOLS}/r8.jar",
                "com.android.tools.r8.D8",
                "--release", "--min-api", "34",
                "--lib", ANDROID_JAR,
                "--output", f"{WORK}/final-dex",
                rest_dex_path,
                f"{WORK}/patch-dex/classes.dex",
            ],
            check=True,
        )
        dex_outputs = sorted(glob.glob(f"{WORK}/final-dex/*.dex"))

        print("[5/8] Compiling clean targetSdk=36 / compileSdk=36 AndroidManifest.xml (com.vroot.app)...")
        clean_axml = compile_clean_manifest(f"{REPO}/app/src/main/AndroidManifest.xml", WORK)
        empty_xml_stub = compile_empty_xml_stub(WORK)

        square_pngs, round_pngs, fg_xmls, dead_xmls, banner_pngs = find_replaceable_entries(BASE_APK)
        sq_icon_192 = render_vroot_icon_png(192, round_mask=False)
        rd_icon_192 = render_vroot_icon_png(192, round_mask=True)

        print("[6/8] Packaging standalone APK (libtermux.so + libvroot.so, 16KB-aligned, zero dangling resources)...")
        unsigned_apk = f"{WORK}/vroot-unsigned.apk"
        aligned_apk = f"{WORK}/vroot-aligned.apk"

        assets_dir = f"{REPO}/app/src/main/assets"
        asset_files = []
        for root, _, files in os.walk(assets_dir):
            for fn in sorted(files):
                full = os.path.join(root, fn)
                rel = "assets/" + os.path.relpath(full, assets_dir).replace(os.sep, "/")
                asset_files.append((rel, full))
        asset_rel_set = {rel for rel, _ in asset_files}

        with zipfile.ZipFile(BASE_APK, "r") as zin, zipfile.ZipFile(unsigned_apk, "w") as zout:
            for info in zin.infolist():
                fn = info.filename
                if fn.startswith("META-INF/") and (
                    fn.endswith(".SF") or fn.endswith(".RSA") or fn == "META-INF/MANIFEST.MF"
                ):
                    continue
                if re.match(r"^classes\d*\.dex$", fn):
                    continue
                if fn in asset_rel_set or is_stripped_root_junk(fn):
                    continue
                # Drop 29.4 MB Termux Bionic bootstrap completely!
                if fn.endswith("/libtermux-bootstrap.so"):
                    continue
                if fn == "AndroidManifest.xml":
                    zi = zipfile.ZipInfo("AndroidManifest.xml", date_time=(1981, 1, 1, 1, 1, 0))
                    zi.compress_type = zipfile.ZIP_DEFLATED
                    zout.writestr(zi, clean_axml, compress_type=zipfile.ZIP_DEFLATED)
                    continue
                if fn in dead_xmls:
                    zi = zipfile.ZipInfo(fn, date_time=(1981, 1, 1, 1, 1, 0))
                    zi.compress_type = zipfile.ZIP_DEFLATED
                    zout.writestr(zi, empty_xml_stub, compress_type=zipfile.ZIP_DEFLATED)
                    continue
                if fn in square_pngs or fn in banner_pngs:
                    zi = zipfile.ZipInfo(fn, date_time=(1981, 1, 1, 1, 1, 0))
                    zi.compress_type = zipfile.ZIP_STORED
                    zout.writestr(zi, sq_icon_192, compress_type=zipfile.ZIP_STORED)
                    continue
                if fn in round_pngs:
                    zi = zipfile.ZipInfo(fn, date_time=(1981, 1, 1, 1, 1, 0))
                    zi.compress_type = zipfile.ZIP_STORED
                    zout.writestr(zi, rd_icon_192, compress_type=zipfile.ZIP_STORED)
                    continue
                if fn in fg_xmls:
                    tinted_fg = tint_adaptive_foreground_axml(zin.read(fn))
                    zi = zipfile.ZipInfo(fn, date_time=(1981, 1, 1, 1, 1, 0))
                    zi.compress_type = info.compress_type
                    zout.writestr(zi, tinted_fg, compress_type=info.compress_type)
                    continue

                raw_bytes = zin.read(fn)
                zi = zipfile.ZipInfo(fn, date_time=info.date_time)
                ct = zipfile.ZIP_STORED if fn.endswith(".so") else info.compress_type
                zi.compress_type = ct
                zi.external_attr = info.external_attr
                zout.writestr(zi, raw_bytes, compress_type=ct)

            # Add 16KB ELF-aligned libvroot.so as ZIP_STORED in lib/arm64-v8a/
            vroot_so_bytes = open(f"{REPO}/build/libvroot.so", "rb").read()
            zi_vr = zipfile.ZipInfo("lib/arm64-v8a/libvroot.so", date_time=(1981, 1, 1, 1, 1, 0))
            zi_vr.compress_type = zipfile.ZIP_STORED
            zi_vr.external_attr = 0o100755 << 16
            zout.writestr(zi_vr, vroot_so_bytes, compress_type=zipfile.ZIP_STORED)

            # Add assets (fonts + rescue-rootfs.zip + optional debian-seed-arm64.tar.zst)
            for rel, full in asset_files:
                zi = zipfile.ZipInfo(rel, date_time=(1981, 1, 1, 1, 1, 0))
                ct = zipfile.ZIP_STORED if rel.endswith((".zip", ".tar.zst", ".zst")) else zipfile.ZIP_DEFLATED
                zi.compress_type = ct
                zout.writestr(zi, open(full, "rb").read(), compress_type=ct)

            # Add merged DEX
            for dex_path in dex_outputs:
                bname = os.path.basename(dex_path)
                zi = zipfile.ZipInfo(bname, date_time=(1981, 1, 1, 1, 1, 0))
                zi.compress_type = zipfile.ZIP_DEFLATED
                zout.writestr(zi, open(dex_path, "rb").read(), compress_type=zipfile.ZIP_DEFLATED)

        align_apk_16kb(unsigned_apk, aligned_apk)

        print("[7/8] Signing vroot-app.apk (v1/v2/v3) & verifying 16KB / Play invariants...")
        staged_signed = f"{WORK}/vroot-app-signed.apk"
        subprocess.run(
            [
                "java", "-cp", f"{TOOLS}/apksigner-root/usr/share/java/*",
                "com.android.apksigner.ApkSignerTool",
                "sign",
                "--ks", KEYSTORE,
                "--ks-pass", f"pass:{KEY_PASS}",
                "--ks-key-alias", KEY_ALIAS,
                "--key-pass", f"pass:{KEY_PASS}",
                "--v1-signing-enabled", "true",
                "--v2-signing-enabled", "true",
                "--v3-signing-enabled", "true",
                "--v4-signing-enabled", "false",
                "--out", staged_signed,
                aligned_apk,
            ],
            check=True,
        )

        os.makedirs(os.path.dirname(OUT_APK), exist_ok=True)
        shutil.copy2(staged_signed, f"{OUT_APK}.tmp")
        os.replace(f"{OUT_APK}.tmp", OUT_APK)

        zipalign_cmd = [ZIPALIGN_BIN, "-c", "-P", "16", "4", OUT_APK] if "bin-36" in ZIPALIGN_BIN else [ZIPALIGN_BIN, "-c", "-p", "4", OUT_APK]
        subprocess.run(zipalign_cmd, check=True)
        subprocess.run(
            [
                "java", "-cp", f"{TOOLS}/apksigner-root/usr/share/java/*",
                "com.android.apksigner.ApkSignerTool", "verify", "--verbose", OUT_APK,
            ],
            check=True,
        )

        # Verify zero dangling resources / Play Store badging invariants
        badging_proc = subprocess.run([AAPT2_BIN, "dump", "badging", OUT_APK], capture_output=True, text=True, check=True)
        assert "warn:" not in badging_proc.stderr and "warn:" not in badging_proc.stdout, (
            f"Unexpected aapt2 badging warnings:\n{badging_proc.stderr}\n{badging_proc.stdout}"
        )
        assert "minSdkVersion:'34'" in badging_proc.stdout, "Expected minSdkVersion:'34'"
        assert "targetSdkVersion:'36'" in badging_proc.stdout, "Expected targetSdkVersion:'36'"
        assert "compileSdkVersion='36'" in badging_proc.stdout, "Expected compileSdkVersion='36'"
        assert "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" not in badging_proc.stdout, "Restricted battery permission must not be present"
        assert "LEANBACK_LAUNCHER" not in badging_proc.stdout, "Unexpected Android TV LEANBACK_LAUNCHER"

        # Verify 16 KB alignment of every .so entry in final signed APK
        with zipfile.ZipFile(OUT_APK, "r") as zf, open(OUT_APK, "rb") as raw_f:
            for info in zf.infolist():
                if not info.filename.endswith(".so"):
                    continue
                assert info.compress_type == zipfile.ZIP_STORED, f"{info.filename} must be ZIP_STORED"
                raw_f.seek(info.header_offset)
                lh = raw_f.read(30)
                fn_len, ex_len = struct.unpack_from("<HH", lh, 26)
                data_off = info.header_offset + 30 + fn_len + ex_len
                assert data_off % 16384 == 0, f"{info.filename} misaligned: {data_off}"
                print(f"    [16KB OK] {info.filename} -> offset {data_off} ({info.file_size:,} bytes)")

        print("[8/8] Building & validating Google Play App Bundle (build/vroot-app.aab)...")
        build_and_validate_aab(unsigned_apk, WORK)

        size_mb = os.path.getsize(OUT_APK) / (1024 * 1024)
        sha256 = hashlib.sha256(open(OUT_APK, "rb").read()).hexdigest()
        print(f"\n[SUCCESS] Built standalone vroot APK: {OUT_APK}")
        print(f"          Size   : {os.path.getsize(OUT_APK):,} bytes ({size_mb:.2f} MiB)")
        print(f"          SHA256 : {sha256}")
    finally:
        shutil.rmtree(WORK, ignore_errors=True)


if __name__ == "__main__":
    main()
