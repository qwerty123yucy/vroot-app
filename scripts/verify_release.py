#!/usr/bin/env python3
"""Formal post-build verifier for standalone vroot-app release APK and AAB artifacts."""
import argparse
import hashlib
import os
import re
import shutil
import struct
import subprocess
import tempfile
import zipfile

REQUIRED_FONTS = {
    "assets/fonts/JetBrainsMonoNL-Regular.ttf",
    "assets/fonts/JetBrainsMonoNL-Bold.ttf",
    "assets/fonts/JetBrainsMonoNL-Italic.ttf",
    "assets/fonts/JetBrainsMonoNL-BoldItalic.ttf",
    "assets/fonts/NotoSansSymbols2-Regular.ttf",
    "assets/fonts/SymbolsNerdFontMono-Regular.ttf",
}

FORBIDDEN_PERMISSIONS = (
    "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
    "MANAGE_EXTERNAL_STORAGE",
    "READ_EXTERNAL_STORAGE",
    "WRITE_EXTERNAL_STORAGE",
    "REQUEST_INSTALL_PACKAGES",
)


def run_capture(cmd: list[str]) -> subprocess.CompletedProcess:
    return subprocess.run(cmd, capture_output=True, text=True, check=True)


def iter_dex_class_descriptors(raw_dex: bytes) -> list[str]:
    string_ids_size, string_ids_off = struct.unpack_from("<II", raw_dex, 0x38)
    type_ids_size, type_ids_off = struct.unpack_from("<II", raw_dex, 0x40)
    class_defs_size, class_defs_off = struct.unpack_from("<II", raw_dex, 0x60)

    def read_uleb128(pos: int) -> tuple[int, int]:
        res = 0
        shift = 0
        while True:
            b = raw_dex[pos]
            pos += 1
            res |= (b & 0x7F) << shift
            if (b & 0x80) == 0:
                return res, pos
            shift += 7

    descriptors = []
    for i in range(class_defs_size):
        (class_idx,) = struct.unpack_from("<I", raw_dex, class_defs_off + i * 32)
        if class_idx >= type_ids_size:
            continue
        (str_idx,) = struct.unpack_from("<I", raw_dex, type_ids_off + class_idx * 4)
        if str_idx >= string_ids_size:
            continue
        (str_data_off,) = struct.unpack_from("<I", raw_dex, string_ids_off + str_idx * 4)
        _, pos = read_uleb128(str_data_off)
        end = raw_dex.index(0, pos)
        descriptors.append(raw_dex[pos:end].decode("utf-8", errors="replace"))
    return descriptors


def verify_elf_16kb(so_path: str, readelf: str, label: str) -> None:
    out = run_capture([readelf, "-lW", so_path]).stdout
    loads = 0
    for line in out.splitlines():
        parts = line.split()
        if not parts:
            continue
        if parts[0] == "LOAD":
            loads += 1
            align = parts[-1]
            if align != "0x4000":
                raise AssertionError(f"{label}: PT_LOAD alignment is {align}, expected 0x4000\n{line}")
        elif parts[0] == "GNU_STACK":
            flags = " ".join(parts[6:-1])
            if "E" in flags:
                raise AssertionError(f"{label}: executable GNU_STACK detected: {line}")
    if loads == 0:
        raise AssertionError(f"{label}: no PT_LOAD segments found")


def verify_vroot_invariants(so_path: str, objdump: str, readelf: str) -> None:
    verify_elf_16kb(so_path, readelf, "libvroot.so")
    hdr = run_capture([readelf, "-h", so_path]).stdout
    if "Type:" not in hdr or "EXEC" not in hdr:
        raise AssertionError(f"libvroot.so must be static ET_EXEC:\n{hdr}")
    dis = run_capture([objdump, "-d", so_path]).stdout
    simd_re = re.compile(r"\b(fmov|ldr\s+[qdsb][0-9]|str\s+[qdsb][0-9]|stp\s+[qd][0-9])")
    x28_re = re.compile(r"\bx28\b")
    x18_re = re.compile(r"\bx18\b")
    zero_x28 = re.compile(r"mov\s*x28,\s*#0x0")
    zero_x18 = re.compile(r"mov\s*x18,\s*#0x0")
    for line in dis.splitlines():
        if simd_re.search(line):
            raise AssertionError(f"libvroot.so contains SIMD/FP instruction: {line}")
        if x28_re.search(line) and not zero_x28.search(line):
            raise AssertionError(f"libvroot.so clobbers Go g-register x28: {line}")
        if x18_re.search(line) and not zero_x18.search(line):
            raise AssertionError(f"libvroot.so touches Android platform register x18: {line}")


def verify_termux_jni(so_path: str, readelf: str) -> None:
    verify_elf_16kb(so_path, readelf, "libtermux.so")
    syms = run_capture([readelf, "--dyn-syms", "-W", so_path]).stdout
    for sym in (
        "Java_com_termux_terminal_JNI_createSubprocess",
        "Java_com_termux_terminal_JNI_setPtyWindowSize",
        "Java_com_termux_terminal_JNI_setPtyUTF8Mode",
        "Java_com_termux_terminal_JNI_waitFor",
        "Java_com_termux_terminal_JNI_close",
    ):
        if sym not in syms:
            raise AssertionError(f"libtermux.so missing JNI export: {sym}")


def verify_apk(args: argparse.Namespace, aapt2: str, apksigner_jar: str, readelf: str, objdump: str) -> None:
    print(f"[verify] Checking APK: {args.apk}")
    badging = run_capture([aapt2, "dump", "badging", args.apk])
    if "warn:" in badging.stderr.lower() or "warn:" in badging.stdout.lower():
        raise AssertionError(f"Unexpected aapt2 badging warnings:\n{badging.stderr}\n{badging.stdout}")

    out = badging.stdout
    for needle in (
        "package: name='com.vroot.app'",
        f"versionCode='{args.expected_version_code}'",
        f"versionName='{args.expected_version_name}'",
        "minSdkVersion:'34'",
        "targetSdkVersion:'36'",
        "compileSdkVersion='36'",
        "native-code: 'arm64-v8a'",
    ):
        if needle not in out:
            raise AssertionError(f"APK badging missing expected field {needle!r}:\n{out[:1200]}")

    for perm in FORBIDDEN_PERMISSIONS:
        if perm in out:
            raise AssertionError(f"APK badging contains forbidden permission {perm}")
    if "LEANBACK_LAUNCHER" in out:
        raise AssertionError("APK badging contains unexpected LEANBACK_LAUNCHER")

    xmltree = run_capture([aapt2, "dump", "xmltree", args.apk, "--file", "AndroidManifest.xml"]).stdout
    if not re.search(r"extractNativeLibs\([^)]+\)=(?:true|\(type 0x12\)0xffffffff)\b", xmltree):
        raise AssertionError(f"AndroidManifest.xml must declare android:extractNativeLibs=\"true\"\n{xmltree[:1200]}")
    if '"android.content.action.DOCUMENTS_PROVIDER"' not in xmltree:
        raise AssertionError("AndroidManifest.xml missing android.content.action.DOCUMENTS_PROVIDER intent action")
    if '"com.vroot.app.documents"' not in xmltree:
        raise AssertionError("AndroidManifest.xml missing com.vroot.app.documents provider authority")

    zipalign = os.path.join(args.build_tools_dir, "zipalign")
    run_capture([zipalign, "-c", "-v", "4", args.apk])
    print("  [PASS] APK zipalign (4-byte stored alignment) verified")

    if args.require_signed:
        sig = run_capture(["java", "-jar", apksigner_jar, "verify", "--verbose", "--print-certs", args.apk]).stdout
        v2_ok = "Verified using v2 scheme (APK Signature Scheme v2): true" in sig
        v3_ok = "Verified using v3 scheme (APK Signature Scheme v3): true" in sig
        if not (v2_ok or v3_ok):
            raise AssertionError(f"APK missing valid v2/v3 signature:\n{sig}")
        if args.expected_signer_sha256:
            want = args.expected_signer_sha256.lower().replace(":", "")
            if want not in sig.lower():
                raise AssertionError(f"APK signer cert digest mismatch (expected {want}):\n{sig}")
        print(f"  [PASS] APK signature verified (v2={v2_ok}, v3={v3_ok})")
    else:
        print("  [INFO] Unsigned release build (signature check skipped)")

    with tempfile.TemporaryDirectory(prefix="vroot-verify-") as tmpdir, zipfile.ZipFile(args.apk, "r") as zf:
        names = set(zf.namelist())
        for font in REQUIRED_FONTS:
            if font not in names:
                raise AssertionError(f"APK missing required font asset: {font}")

        for req_asset in ("assets/rescue-rootfs.zip", "assets/rescue-rootfs.sha256"):
            if req_asset not in names:
                raise AssertionError(f"APK missing required asset: {req_asset}")
        rescue_info = zf.getinfo("assets/rescue-rootfs.zip")
        if rescue_info.compress_type != zipfile.ZIP_STORED:
            raise AssertionError("assets/rescue-rootfs.zip must be ZIP_STORED (uncompressed)")

        expect_seed = "+debian" in args.expected_version_name
        has_seed_archive = "assets/debian-seed-arm64.tar.zst" in names
        has_seed_stamp = "assets/debian-seed-arm64.sha256" in names
        if expect_seed:
            if not has_seed_archive or not has_seed_stamp:
                raise AssertionError(
                    "seed-debian build must bundle both assets/debian-seed-arm64.tar.zst and assets/debian-seed-arm64.sha256"
                )
            seed_info = zf.getinfo("assets/debian-seed-arm64.tar.zst")
            if seed_info.compress_type != zipfile.ZIP_STORED:
                raise AssertionError("assets/debian-seed-arm64.tar.zst must be ZIP_STORED (uncompressed)")
            seed_sha = hashlib.sha256(zf.read("assets/debian-seed-arm64.tar.zst")).hexdigest()[:24]
            seed_stamp = zf.read("assets/debian-seed-arm64.sha256").decode("utf-8").strip()
            if not seed_stamp.endswith(f"-{seed_sha}"):
                raise AssertionError(
                    f"debian-seed-arm64.sha256 mismatch: {seed_stamp!r} does not end with -{seed_sha}"
                )
        elif has_seed_archive or has_seed_stamp:
            raise AssertionError("Standalone (non-seed) build must not bundle debian-seed-arm64 assets")

        so_entries = sorted(n for n in names if n.endswith(".so"))
        expected_sos = ["lib/arm64-v8a/libtermux.so", "lib/arm64-v8a/libvroot.so"]
        if so_entries != expected_sos:
            raise AssertionError(f"Unexpected .so entries in APK: {so_entries} (expected {expected_sos})")

        libvroot_path = zf.extract("lib/arm64-v8a/libvroot.so", tmpdir)
        libtermux_path = zf.extract("lib/arm64-v8a/libtermux.so", tmpdir)
        verify_vroot_invariants(libvroot_path, objdump, readelf)
        verify_termux_jni(libtermux_path, readelf)

        # Verify rescue-rootfs.sha256 matches bundled rescue-rootfs.zip + libvroot.so
        rescue_sha = hashlib.sha256(zf.read("assets/rescue-rootfs.zip")).hexdigest()[:24]
        vroot_sha = hashlib.sha256(open(libvroot_path, "rb").read()).hexdigest()[:16]
        expected_stamp = f"rescue-{rescue_sha}-{vroot_sha}"
        actual_stamp = zf.read("assets/rescue-rootfs.sha256").decode("utf-8").strip()
        if actual_stamp != expected_stamp:
            raise AssertionError(f"rescue-rootfs.sha256 mismatch: {actual_stamp!r} != {expected_stamp!r}")

        # Verify zero hiddenapibypass classes & presence of new optimization classes across all DEX files
        dex_names = sorted(n for n in names if re.match(r"^classes\d*\.dex$", n))
        if not dex_names:
            raise AssertionError("APK contains no classes*.dex")
        all_classes = set()
        for dn in dex_names:
            for desc in iter_dex_class_descriptors(zf.read(dn)):
                if desc.startswith("Lorg/lsposed/"):
                    raise AssertionError(f"Forbidden hiddenapibypass class found in {dn}: {desc}")
                all_classes.add(desc)
        for req_cls in (
            "Lcom/termux/app/TermuxActivity;",
            "Lcom/termux/app/vroot/VRootContainerManager;",
            "Lcom/termux/view/GlyphWidthCache;",
        ):
            if req_cls not in all_classes:
                raise AssertionError(f"Expected class missing from APK DEX: {req_cls}")

    print(
        f"  [PASS] APK invariants verified (badging, 16KB ELF for libtermux.so + libvroot.so, "
        f"zero SIMD/x18/x28, zero hiddenapibypass, stamp={actual_stamp})"
    )


def verify_aab(args: argparse.Namespace, readelf: str, objdump: str) -> None:
    print(f"[verify] Checking AAB: {args.aab}")
    with tempfile.TemporaryDirectory(prefix="vroot-aab-verify-") as tmpdir, zipfile.ZipFile(args.aab, "r") as zf:
        names = set(zf.namelist())
        for req in (
            "BundleConfig.pb",
            "base/manifest/AndroidManifest.xml",
            "base/resources.pb",
            "base/lib/arm64-v8a/libtermux.so",
            "base/lib/arm64-v8a/libvroot.so",
            "base/assets/rescue-rootfs.zip",
            "base/assets/rescue-rootfs.sha256",
        ):
            if req not in names:
                raise AssertionError(f"AAB missing required entry: {req}")

        expect_seed = "+debian" in args.expected_version_name
        has_aab_seed = "base/assets/debian-seed-arm64.tar.zst" in names
        has_aab_seed_stamp = "base/assets/debian-seed-arm64.sha256" in names
        if expect_seed and (not has_aab_seed or not has_aab_seed_stamp):
            raise AssertionError("seed-debian AAB missing base/assets/debian-seed-arm64.{tar.zst,sha256}")
        if not expect_seed and (has_aab_seed or has_aab_seed_stamp):
            raise AssertionError("Standalone AAB must not bundle base/assets/debian-seed-arm64.*")

        libvroot_path = zf.extract("base/lib/arm64-v8a/libvroot.so", tmpdir)
        libtermux_path = zf.extract("base/lib/arm64-v8a/libtermux.so", tmpdir)
        verify_vroot_invariants(libvroot_path, objdump, readelf)
        verify_termux_jni(libtermux_path, readelf)

        dex_names = sorted(n for n in names if re.match(r"^base/dex/classes\d*\.dex$", n))
        if not dex_names:
            raise AssertionError("AAB contains no base/dex/classes*.dex")
        for dn in dex_names:
            for desc in iter_dex_class_descriptors(zf.read(dn)):
                if desc.startswith("Lorg/lsposed/"):
                    raise AssertionError(f"Forbidden hiddenapibypass class found in AAB {dn}: {desc}")

    if args.require_signed:
        jarsigner = shutil.which("jarsigner")
        if not jarsigner:
            raise FileNotFoundError("jarsigner not found on PATH to verify signed AAB")
        js = run_capture([jarsigner, "-verify", args.aab]).stdout
        if "jar verified" not in js.lower():
            raise AssertionError(f"AAB jarsigner verification failed:\n{js}")
        if args.expected_signer_sha256:
            keytool = shutil.which("keytool")
            if not keytool:
                raise FileNotFoundError("keytool not found on PATH to verify AAB signer certificate")
            cert_out = run_capture([keytool, "-printcert", "-jarfile", args.aab]).stdout
            want = args.expected_signer_sha256.lower().replace(":", "")
            norm = cert_out.lower().replace(":", "")
            if want not in norm:
                raise AssertionError(f"AAB signer cert digest mismatch (expected {want}):\n{cert_out}")
        print("  [PASS] AAB JAR upload signature & signer certificate verified")

    if args.bundletool_jar and os.path.isfile(args.bundletool_jar):
        run_capture(["java", "-jar", args.bundletool_jar, "validate", f"--bundle={args.aab}"])
        cfg = run_capture(["java", "-jar", args.bundletool_jar, "dump", "config", f"--bundle={args.aab}"]).stdout
        if "PAGE_ALIGNMENT_16K" not in cfg:
            raise AssertionError(f"AAB BundleConfig missing PAGE_ALIGNMENT_16K:\n{cfg}")
        print("  [PASS] AAB passed bundletool validate & PAGE_ALIGNMENT_16K config check")
    elif args.require_bundletool:
        raise FileNotFoundError(
            f"bundletool is required (--require-bundletool) but not found at {args.bundletool_jar!r}"
        )
    else:
        print("  [INFO] bundletool jar not configured; structural/ELF/DEX/JAR-sig AAB checks passed")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True)
    parser.add_argument("--aab", required=True)
    parser.add_argument("--expected-version-code", required=True)
    parser.add_argument("--expected-version-name", required=True)
    parser.add_argument("--build-tools-dir", required=True)
    parser.add_argument("--llvm-bin-dir", required=True)
    parser.add_argument("--require-signed", action="store_true")
    parser.add_argument("--expected-signer-sha256", default="")
    parser.add_argument("--bundletool-jar", default="")
    parser.add_argument("--require-bundletool", action="store_true")
    args = parser.parse_args()

    aapt2 = os.path.join(args.build_tools_dir, "aapt2")
    apksigner_jar = os.path.join(args.build_tools_dir, "lib", "apksigner.jar")
    readelf = os.path.join(args.llvm_bin_dir, "llvm-readelf")
    objdump = os.path.join(args.llvm_bin_dir, "llvm-objdump")

    verify_apk(args, aapt2, apksigner_jar, readelf, objdump)
    verify_aab(args, readelf, objdump)
    print("[SUCCESS] All release APK and AAB verification checks passed.")


if __name__ == "__main__":
    main()
