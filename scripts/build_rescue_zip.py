#!/usr/bin/env python3
"""Build minimal self-contained rescue-rootfs.zip (~1.3 MB) for standalone vroot-app."""
import hashlib
import os
import shutil
import subprocess
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
VROOT_C_REPO = os.environ.get("VROOT_C_REPO", os.path.join(os.path.dirname(ROOT), "vroot"))
RESCUE_BIN_DIR = os.path.join(ROOT, "rescue", "bin")
BB_SRC = os.path.join(RESCUE_BIN_DIR, "busybox")
ZSTDCAT_BIN = os.path.join(RESCUE_BIN_DIR, "zstdcat")
VROOT_BIN_SRC = os.environ.get("VROOT_BIN_SRC", os.path.join(VROOT_C_REPO, "build", "vroot"))
LIBVROOT_OUT = os.path.join(ROOT, "build", "libvroot.so")
OUT_ZIP = os.path.join(ROOT, "app", "src", "main", "assets", "rescue-rootfs.zip")
OUT_STAMP = os.path.join(ROOT, "app", "src", "main", "assets", "rescue-rootfs.sha256")


def main():
    os.makedirs(RESCUE_BIN_DIR, exist_ok=True)
    os.makedirs(os.path.dirname(LIBVROOT_OUT), exist_ok=True)
    os.makedirs(os.path.dirname(OUT_ZIP), exist_ok=True)

    # Seed persistent rescue/bin copies if only initial build staging exists
    if not os.path.isfile(BB_SRC) and os.path.isfile("/tmp/vr-debs/bb/usr/bin/busybox"):
        shutil.copy2("/tmp/vr-debs/bb/usr/bin/busybox", BB_SRC)
        os.chmod(BB_SRC, 0o755)
    if not os.path.isfile(ZSTDCAT_BIN) and os.path.isfile(f"{ROOT}/build/rescue-bin/zstdcat"):
        shutil.copy2(f"{ROOT}/build/rescue-bin/zstdcat", ZSTDCAT_BIN)
        subprocess.run(["strip", "--strip-unneeded", ZSTDCAT_BIN], check=True)
        os.chmod(ZSTDCAT_BIN, 0o755)

    # 1. Stage and strip libvroot.so (preserving 16 KB PT_LOAD alignment)
    shutil.copy2(VROOT_BIN_SRC, LIBVROOT_OUT)
    subprocess.run(["strip", "--strip-unneeded", LIBVROOT_OUT], check=True)
    os.chmod(LIBVROOT_OUT, 0o755)

    busybox_bytes = open(BB_SRC, "rb").read()
    zstdcat_bytes = open(ZSTDCAT_BIN, "rb").read()
    vroot_ctl_bytes = open(f"{ROOT}/rescue/vroot-ctl", "rb").read()
    profile_bytes = open(f"{ROOT}/rescue/profile", "rb").read()

    # Enumerate busybox applets so standard commands (/bin/sh, /bin/tar, /usr/bin/env, etc.) work
    applets_out = subprocess.check_output([BB_SRC, "--list-full"], text=True)
    symlinks = []
    for rel in applets_out.splitlines():
        rel = rel.strip().lstrip("/")
        if not rel or rel == "bin/busybox" or rel == "usr/bin/busybox":
            continue
        depth = rel.count("/")
        target = ("../" * depth) + "bin/busybox"
        symlinks.append(f"{target}<-{rel}")

    def put_deterministic(zf: zipfile.ZipFile, arcname: str, data: bytes | str):
        zi = zipfile.ZipInfo(arcname, date_time=(1981, 1, 1, 1, 1, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zf.writestr(zi, data, compress_type=zipfile.ZIP_DEFLATED)

    with zipfile.ZipFile(OUT_ZIP, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
        put_deterministic(zf, "bin/busybox", busybox_bytes)
        put_deterministic(zf, "bin/zstdcat", zstdcat_bytes)
        put_deterministic(zf, "bin/vroot-ctl", vroot_ctl_bytes)
        put_deterministic(zf, "etc/profile", profile_bytes)
        put_deterministic(zf, "etc/vroot-rescue", "vroot-rescue\n")
        put_deterministic(zf, "etc/passwd", "root:x:0:0:root:/root:/bin/sh\nnobody:x:65534:65534:nobody:/nonexistent:/bin/false\n")
        put_deterministic(zf, "etc/group", "root:x:0:\nnogroup:x:65534:\n")
        put_deterministic(zf, "etc/resolv.conf", "nameserver 8.8.8.8\nnameserver 1.1.1.1\n")
        put_deterministic(zf, "etc/hosts", "127.0.0.1 localhost\n::1 localhost\n")
        put_deterministic(zf, "SYMLINKS.txt", "\n".join(symlinks) + "\n")

    zip_sha = hashlib.sha256(open(OUT_ZIP, "rb").read()).hexdigest()[:24]
    vroot_sha = hashlib.sha256(open(LIBVROOT_OUT, "rb").read()).hexdigest()[:16]
    stamp = f"rescue-{zip_sha}-{vroot_sha}"
    with open(OUT_STAMP, "w", encoding="utf-8") as sf:
        sf.write(stamp + "\n")

    print(f"[ok] libvroot.so      : {os.path.getsize(LIBVROOT_OUT):,} bytes")
    print(f"[ok] rescue-rootfs.zip: {os.path.getsize(OUT_ZIP):,} bytes ({len(symlinks)} busybox applet symlinks, stamp={stamp})")


if __name__ == "__main__":
    main()
