#!/usr/bin/env bash
# Native-kernel end-to-end verification on `avf` (ARM64 Linux 6.12, unprivileged uid=65534):
#   1. VROOT_FORCE_ANON_EXEC=1 (future-Android app_data_file PROT_EXEC block simulation)
#   2. Standalone libvroot.so + rescue-rootfs.zip + FIFO streaming .tar.zst import + .l2s hardlinks
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
TMP_EXTRACT=""
cleanup() {
    if [ -n "$TMP_EXTRACT" ] && [ -d "$TMP_EXTRACT" ]; then
        rm -rf "$TMP_EXTRACT"
    fi
}
trap cleanup EXIT

APK_PATH=""
LIBVROOT="$REPO/app/build/generated/vroot/jniLibs/arm64-v8a/libvroot.so"
RESCUE_ZIP="$REPO/app/build/generated/vroot/assets/rescue-rootfs.zip"

while [ $# -gt 0 ]; do
    case "$1" in
        --apk)        APK_PATH="$2"; shift 2 ;;
        --libvroot)   LIBVROOT="$2"; shift 2 ;;
        --rescue-zip) RESCUE_ZIP="$2"; shift 2 ;;
        *) echo "Usage: $0 [--apk <vroot-app.apk>] [--libvroot <path> --rescue-zip <path>]" >&2; exit 2 ;;
    esac
done

if [ -n "$APK_PATH" ]; then
    TMP_EXTRACT="$(mktemp -d /tmp/vroot-e2e-extract.XXXXXX)"
    python3 -c '
import os, sys, zipfile
apk, out = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, "r") as zf:
    for src, dst in (("lib/arm64-v8a/libvroot.so", "libvroot.so"), ("assets/rescue-rootfs.zip", "rescue-rootfs.zip")):
        p = os.path.join(out, dst)
        with open(p, "wb") as f:
            f.write(zf.read(src))
        if dst.endswith(".so"):
            os.chmod(p, 0o755)
' "$APK_PATH" "$TMP_EXTRACT"
    LIBVROOT="$TMP_EXTRACT/libvroot.so"
    RESCUE_ZIP="$TMP_EXTRACT/rescue-rootfs.zip"
fi

if [ ! -f "$LIBVROOT" ] || [ ! -f "$RESCUE_ZIP" ]; then
    echo "ERROR: Missing libvroot.so ($LIBVROOT) or rescue-rootfs.zip ($RESCUE_ZIP). Pass --apk <path> or build with Gradle first." >&2
    exit 1
fi

if ! ssh -o ConnectTimeout=3 avf 'true' 2>/dev/null; then
    echo "ERROR: avf VM is not reachable via ssh avf" >&2
    exit 1
fi

echo "[1/3] Uploading standalone libvroot.so & rescue-rootfs.zip to avf..."
scp -q "$LIBVROOT" "$RESCUE_ZIP" avf:/tmp/

echo "[2/3] Testing VROOT_FORCE_ANON_EXEC=1 (anonymous execmem loader + ld.so mmap trap)..."
ssh avf 'bash -euo pipefail -c '\''
rm -rf /tmp/vr_anon_test
mkdir -p /tmp/vr_anon_test/{bin,etc,tmp,root,dev,proc,sys,.l2s}
cp /etc/passwd /etc/group /etc/ld.so.cache /tmp/vr_anon_test/etc/ 2>/dev/null || true

cat << "EOF" > /tmp/vr_anon_prog.c
#include <pthread.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;

static void *worker(void *arg) {
    (void)arg;
    for (int i = 0; i < 50; i++) {
        if (getuid() != 0) _exit(2);
    }
    return NULL;
}

int main(void) {
    /* 1. Verify zero file-backed r-xp guest mappings in /proc/self/maps (except vroot at 0x3000000000 and [vdso]) */
    FILE *fp = fopen("/proc/self/maps", "r");
    if (!fp) return 10;
    char line[1024];
    int anon_rx = 0;
    while (fgets(line, sizeof(line), fp)) {
        if (strstr(line, " r-xp ")) {
            if (strncmp(line, "3000", 4) == 0 || strstr(line, "[vdso]")) continue;
            /* Must be anonymous (inode 0) when VROOT_FORCE_ANON_EXEC=1! */
            unsigned long lo, hi, off, ino = 999;
            char perms[8], dev[16];
            if (sscanf(line, "%lx-%lx %7s %lx %15s %lu", &lo, &hi, perms, &off, dev, &ino) >= 6) {
                if (ino != 0) {
                    fprintf(stderr, "Unexpected file-backed RX VMA under ANON_EXEC: %s", line);
                    return 11;
                }
                anon_rx++;
            }
        }
    }
    fclose(fp);
    if (anon_rx < 2) {
        fprintf(stderr, "Expected >=2 anonymous RX VMAs (main + libc/ld.so), got %d\n", anon_rx);
        return 12;
    }

    /* 2. Pthread + posix_spawn (vfork + execve) under ANON_EXEC */
    pthread_t th[4];
    for (int i = 0; i < 4; i++) pthread_create(&th[i], NULL, worker, NULL);
    for (int i = 0; i < 4; i++) pthread_join(th[i], NULL);

    pid_t child = 0;
    char *argv[] = { "/bin/uname", "-s", NULL };
    if (posix_spawn(&child, "/bin/uname", NULL, NULL, argv, environ) != 0) return 13;
    int st = 0;
    waitpid(child, &st, 0);
    if (!WIFEXITED(st) || WEXITSTATUS(st) != 0) return 14;

    printf("  [PASS] VROOT_FORCE_ANON_EXEC=1 verified (%d anonymous RX segments, pthreads + posix_spawn OK)\n", anon_rx);
    return 0;
}
EOF

gcc -O2 -pthread /tmp/vr_anon_prog.c -o /tmp/vr_anon_test/root/vr_anon_prog
chown -R 65534:65534 /tmp/vr_anon_test
chmod 755 /tmp/libvroot.so

VROOT_FORCE_ANON_EXEC=1 setpriv --reuid=65534 --regid=65534 --clear-groups \
    /tmp/libvroot.so --kill-on-exit --strict-id0 -l \
    -r /tmp/vr_anon_test -b /bin:/bin -b /usr:/usr -b /lib:/lib \
    $( [ -d /lib64 ] && echo "-b /lib64:/lib64" ) \
    -w /root -- /root/vr_anon_prog

VROOT_FORCE_ANON_EXEC=1 setpriv --reuid=65534 --regid=65534 --clear-groups \
    /tmp/libvroot.so --kill-on-exit --strict-id0 -l \
    -r /tmp/vr_anon_test -b /bin:/bin -b /usr:/usr -b /lib:/lib \
    -w /root -- /usr/bin/python3 -c "import hashlib, ctypes; assert len(hashlib.sha256(b\"vroot\").hexdigest()) == 64; print(\"  [PASS] Python3 dynamic C-extension dlopen under VROOT_FORCE_ANON_EXEC=1 OK\")"
rm -rf /tmp/vr_anon_test /tmp/vr_anon_prog.c
'\'''

echo "[3/3] Testing standalone rescue-rootfs.zip + FIFO streaming .tar.zst import..."
ssh avf 'python3 - << "PY"
import os, shutil, subprocess, tempfile, threading, zipfile

work = "/tmp/vr_standalone_e2e"
shutil.rmtree(work, ignore_errors=True)
rescue_dir = f"{work}/files/containers/rescue"
rescue_rootfs = f"{rescue_dir}/rootfs"
os.makedirs(f"{rescue_dir}/shm", mode=0o1777, exist_ok=True)
os.makedirs(f"{rescue_dir}/sysdata/sys_empty", mode=0o755, exist_ok=True)
os.makedirs(f"{work}/files/tmp", mode=0o700, exist_ok=True)
os.makedirs(rescue_rootfs, exist_ok=True)

# 1. Replicate VRootContainerManager.ensureInitialized() extraction
symlinks = []
with zipfile.ZipFile("/tmp/rescue-rootfs.zip", "r") as zf:
    for info in zf.infolist():
        name = info.filename
        if name == "SYMLINKS.txt":
            for line in zf.read(name).decode().splitlines():
                if "<-" in line:
                    t, rel = line.split("<-", 1)
                    symlinks.append((t, rel))
            continue
        dst = os.path.join(rescue_rootfs, name)
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        with open(dst, "wb") as f:
            f.write(zf.read(name))
        os.chmod(dst, 0o755 if name.startswith("bin/") else 0o644)

for t, rel in symlinks:
    lp = os.path.join(rescue_rootfs, rel)
    os.makedirs(os.path.dirname(lp), exist_ok=True)
    os.symlink(t, lp)

for d in ("root", "tmp", "proc", "sys", "dev", ".l2s"):
    os.makedirs(os.path.join(rescue_rootfs, d), exist_ok=True)

# 2a. Build Archive A: standard rootfs tarball with real LNKTYPE hardlinks + CHRTYPE device node (/dev/console),
#     imported under VROOT_FORCE_L2S=1 + PROOT_L2S_DIR=.staging-import/.l2s (simulating Android app_data_file SELinux)
sample_src = f"{work}/sample_src/debian-rootfs"
os.makedirs(f"{sample_src}/bin", exist_ok=True)
os.makedirs(f"{sample_src}/usr/bin", exist_ok=True)
os.makedirs(f"{sample_src}/etc", exist_ok=True)
os.makedirs(f"{sample_src}/dev", exist_ok=True)
shutil.copy2(f"{rescue_rootfs}/bin/busybox", f"{sample_src}/bin/busybox")
os.chmod(f"{sample_src}/bin/busybox", 0o755)
for app in ("sh", "stat", "cat", "id", "grep"):
    os.symlink("busybox", f"{sample_src}/bin/{app}")
with open(f"{sample_src}/usr/share_hl_a", "w") as f:
    f.write("HARDLINK_PAYLOAD_OK\n")
os.link(f"{sample_src}/usr/share_hl_a", f"{sample_src}/usr/share_hl_b")
os.link(f"{sample_src}/usr/share_hl_a", f"{sample_src}/usr/share_hl_c")
os.mknod(f"{sample_src}/dev/console", 0o600 | 0o020000, os.makedev(5, 1))
os.symlink("/nonexistent/termux/resolv.conf", f"{sample_src}/etc/resolv.conf")

archive_a = f"{work}/debian-std.tar.zst"
subprocess.run(
    f"tar -cf - -C {work}/sample_src . | zstd -1 -f -o {archive_a}",
    shell=True, check=True,
)
stage_l2s = f"{work}/files/containers/.staging-import/.l2s"
os.makedirs(stage_l2s, exist_ok=True)
subprocess.run(["chown", "-R", "65534:65534", f"{work}/files"], check=True)

def run_fifo_import(archive_path, hint_name):
    fifo_path = f"{work}/files/tmp/import.fifo"
    if os.path.exists(fifo_path):
        os.unlink(fifo_path)
    os.mkfifo(fifo_path, 0o600)
    os.chown(fifo_path, 65534, 65534)
    os.makedirs(stage_l2s, exist_ok=True)
    subprocess.run(["chown", "-R", "65534:65534", f"{work}/files/containers"], check=True)

    def pump():
        with open(archive_path, "rb") as fin, open(fifo_path, "wb") as fout:
            shutil.copyfileobj(fin, fout, 65536)

    t = threading.Thread(target=pump, daemon=True)
    t.start()
    subprocess.run([
        "setpriv", "--reuid=65534", "--regid=65534", "--clear-groups",
        "/tmp/libvroot.so", "--kill-on-exit", "--strict-id0", "-l",
        "-r", rescue_rootfs, "-w", "/root",
        "-b", "/sys:/sys",
        "-b", f"{rescue_dir}/sysdata/sys_empty:/sys/fs/selinux",
        "-b", "/dev/urandom:/dev/random",
        "-b", f"{rescue_dir}/shm:/dev/shm",
        "-b", f"{work}/files/containers:/host-containers",
        "-b", f"{work}/files/tmp:/host-tmp",
        "--clean-env",
        "-E", "HOME=/root", "-E", "USER=root",
        "-E", "VROOT_FORCE_L2S=1",
        "-E", f"PROOT_L2S_DIR={stage_l2s}",
        "-E", "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "--", "/bin/vroot-ctl", "import-stream", hint_name, "/host-tmp/import.fifo"
    ], check=True)
    t.join(timeout=5)

run_fifo_import(archive_a, "debian-std.tar.zst")

deb_dir = f"{work}/files/containers/debian"
out_a = subprocess.check_output([
    "setpriv", "--reuid=65534", "--regid=65534", "--clear-groups",
    "/tmp/libvroot.so", "--kill-on-exit", "--strict-id0", "-l",
    "-r", f"{deb_dir}/rootfs", "-w", "/root",
    "-E", f"PROOT_L2S_DIR={deb_dir}/rootfs/.l2s",
    "-E", "PATH=/bin:/usr/bin",
    "--", "/bin/sh", "-c",
    "echo UID=$(id -u) NLINK=$(stat -c %h /usr/share_hl_b) DATA=$(cat /usr/share_hl_c) DNS=$(grep -c nameserver /etc/resolv.conf)"
], text=True).strip()
print("  Archive A (LNKTYPE + VROOT_FORCE_L2S=1 + CHRTYPE dev/console) probe:", out_a)
assert out_a == "UID=0 NLINK=3 DATA=HARDLINK_PAYLOAD_OK DNS=2", f"Unexpected A: {out_a}"

# 2b. Build Archive B: proot-distro v4 backup layout (containers/debian/rootfs + sibling containers/debian/.l2s
#     with raw Termux-prefixed .l2s symlinks unpacked BEFORE containers/debian/.l2s!)
pd_base = f"{work}/pd_src/containers/debian"
os.makedirs(f"{pd_base}/rootfs/bin", exist_ok=True)
os.makedirs(f"{pd_base}/rootfs/usr", exist_ok=True)
os.makedirs(f"{pd_base}/rootfs/etc", exist_ok=True)
os.makedirs(f"{pd_base}/.l2s", exist_ok=True)
shutil.copy2(f"{rescue_rootfs}/bin/busybox", f"{pd_base}/rootfs/bin/busybox")
os.chmod(f"{pd_base}/rootfs/bin/busybox", 0o755)
for app in ("sh", "stat", "cat", "id", "grep"):
    os.symlink("busybox", f"{pd_base}/rootfs/bin/{app}")
old_termux_l2s = "/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/.l2s"
with open(f"{pd_base}/.l2s/.l2s.pdfile0001.0002", "w") as f:
    f.write("PROOT_DISTRO_SIBLING_L2S_OK\n")
os.symlink(f"{old_termux_l2s}/.l2s.pdfile0001.0002", f"{pd_base}/.l2s/.l2s.pdfile0001")
os.symlink(f"{old_termux_l2s}/.l2s.pdfile0001", f"{pd_base}/rootfs/usr/pd_hl_1")
os.symlink(f"{old_termux_l2s}/.l2s.pdfile0001", f"{pd_base}/rootfs/usr/pd_hl_2")

# Explicitly put rootfs/ BEFORE .l2s/ in tar stream to test out-of-order dangling .l2s utimensat!
archive_b = f"{work}/debian-proot-v4.tar.zst"
subprocess.run(
    f"tar -cf - -C {work}/pd_src containers/debian/rootfs containers/debian/.l2s | zstd -1 -f -o {archive_b}",
    shell=True, check=True,
)
run_fifo_import(archive_b, "debian-proot-v4.tar.zst")

out_b = subprocess.check_output([
    "setpriv", "--reuid=65534", "--regid=65534", "--clear-groups",
    "/tmp/libvroot.so", "--kill-on-exit", "--strict-id0", "-l",
    "-r", f"{deb_dir}/rootfs", "-w", "/root",
    "-E", f"PROOT_L2S_DIR={deb_dir}/rootfs/.l2s",
    "-E", "PATH=/bin:/usr/bin",
    "--", "/bin/sh", "-c",
    "echo UID=$(id -u) NLINK=$(stat -c %h /usr/pd_hl_1) DATA=$(cat /usr/pd_hl_2)"
], text=True).strip()
print("  Archive B (proot-distro v4 sibling .l2s + out-of-order symlinks) probe:", out_b)
assert out_b == "UID=0 NLINK=2 DATA=PROOT_DISTRO_SIBLING_L2S_OK", f"Unexpected B: {out_b}"
print("  [PASS] Both standard LNKTYPE and proot-distro v4 sibling .l2s imports verified OK!")
shutil.rmtree(work, ignore_errors=True)
PY'
