#!/usr/bin/env python3
"""Build deterministic rescue-rootfs.zip and rescue-rootfs.sha256 for vroot-app."""
import argparse
import hashlib
import os
import subprocess
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RESCUE_DIR = os.path.join(ROOT, "rescue")
BB_SRC = os.path.join(RESCUE_DIR, "bin", "busybox")
ZSTDCAT_SRC = os.path.join(RESCUE_DIR, "bin", "zstdcat")
APPLETS_TXT = os.path.join(RESCUE_DIR, "busybox-applets.txt")
VROOT_CTL_SRC = os.path.join(RESCUE_DIR, "vroot-ctl")
PROFILE_SRC = os.path.join(RESCUE_DIR, "profile")
ZONEINFO_SRC = os.path.join(RESCUE_DIR, "zoneinfo", "America", "Los_Angeles")


def load_applets(verify: bool) -> list[str]:
    if not os.path.isfile(APPLETS_TXT):
        raise FileNotFoundError(f"Missing busybox applet manifest: {APPLETS_TXT}")
    recorded = [
        line.strip().lstrip("/")
        for line in open(APPLETS_TXT, "r", encoding="utf-8")
        if line.strip()
    ]
    if verify:
        live = sorted({
            line.strip().lstrip("/")
            for line in subprocess.check_output([BB_SRC, "--list-full"], text=True).splitlines()
            if line.strip()
        })
        if live != sorted(set(recorded)):
            raise RuntimeError(
                f"{APPLETS_TXT} does not match `busybox --list-full` "
                f"(recorded={len(recorded)}, live={len(live)})"
            )
    return recorded


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--libvroot",
        required=True,
        help="Path to stripped 16 KB-aligned libvroot.so (hashed into rescue-rootfs.sha256 stamp)",
    )
    parser.add_argument(
        "--out-dir",
        required=True,
        help="Output directory where rescue-rootfs.zip and rescue-rootfs.sha256 will be written",
    )
    parser.add_argument(
        "--verify-applets",
        action="store_true",
        help="Execute rescue/bin/busybox --list-full to verify rescue/busybox-applets.txt",
    )
    args = parser.parse_args()

    os.makedirs(args.out_dir, exist_ok=True)
    out_zip = os.path.join(args.out_dir, "rescue-rootfs.zip")
    out_stamp = os.path.join(args.out_dir, "rescue-rootfs.sha256")

    busybox_bytes = open(BB_SRC, "rb").read()
    zstdcat_bytes = open(ZSTDCAT_SRC, "rb").read()
    vroot_ctl_bytes = open(VROOT_CTL_SRC, "rb").read()
    profile_bytes = open(PROFILE_SRC, "rb").read()
    zoneinfo_bytes = open(ZONEINFO_SRC, "rb").read()
    libvroot_bytes = open(args.libvroot, "rb").read()

    symlinks = []
    for rel in load_applets(verify=args.verify_applets):
        if rel in ("bin/busybox", "usr/bin/busybox"):
            continue
        depth = rel.count("/")
        target = ("../" * depth) + "bin/busybox"
        symlinks.append(f"{target}<-{rel}")

    def put_deterministic(zf: zipfile.ZipFile, arcname: str, data: bytes | str) -> None:
        zi = zipfile.ZipInfo(arcname, date_time=(1981, 1, 1, 1, 1, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zf.writestr(zi, data, compress_type=zipfile.ZIP_DEFLATED)

    with zipfile.ZipFile(out_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
        put_deterministic(zf, "bin/busybox", busybox_bytes)
        put_deterministic(zf, "bin/zstdcat", zstdcat_bytes)
        put_deterministic(zf, "bin/vroot-ctl", vroot_ctl_bytes)
        put_deterministic(zf, "etc/profile", profile_bytes)
        put_deterministic(zf, "etc/localtime", zoneinfo_bytes)
        put_deterministic(zf, "etc/timezone", "America/Los_Angeles\n")
        put_deterministic(zf, "usr/share/zoneinfo/America/Los_Angeles", zoneinfo_bytes)
        put_deterministic(zf, "etc/vroot-rescue", "vroot-rescue\n")
        put_deterministic(
            zf,
            "etc/passwd",
            "root:x:0:0:root:/root:/bin/sh\nnobody:x:65534:65534:nobody:/nonexistent:/bin/false\n",
        )
        put_deterministic(zf, "etc/group", "root:x:0:\nnogroup:x:65534:\n")
        put_deterministic(zf, "etc/resolv.conf", "nameserver 8.8.8.8\nnameserver 1.1.1.1\n")
        put_deterministic(zf, "etc/hosts", "127.0.0.1 localhost\n::1 localhost\n")
        put_deterministic(zf, "SYMLINKS.txt", "\n".join(symlinks) + "\n")

    zip_sha = hashlib.sha256(open(out_zip, "rb").read()).hexdigest()[:24]
    vroot_sha = hashlib.sha256(libvroot_bytes).hexdigest()[:16]
    stamp = f"rescue-{zip_sha}-{vroot_sha}"
    with open(out_stamp, "w", encoding="utf-8") as sf:
        sf.write(stamp + "\n")

    print(f"[ok] libvroot.so      : {len(libvroot_bytes):,} bytes (sha256={vroot_sha}...)")
    print(f"[ok] rescue-rootfs.zip: {os.path.getsize(out_zip):,} bytes ({len(symlinks)} busybox applet symlinks, stamp={stamp})")


if __name__ == "__main__":
    main()
