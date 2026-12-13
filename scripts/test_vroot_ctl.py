#!/usr/bin/env python3
"""Safe E2E & regression tests for rescue/vroot-ctl (lock, staging, recovery, and /.l2s safety)."""
import io
import os
import re
import shutil
import subprocess
import tarfile
import tempfile
import zipfile

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
VROOT_CTL = os.path.join(REPO, "rescue", "vroot-ctl")
BUILD_RESCUE_PY = os.path.join(REPO, "scripts", "build_rescue_zip.py")
RESCUE_ZIP = os.path.join(REPO, "app", "src", "main", "assets", "rescue-rootfs.zip")


def snapshot_host_l2s():
    """Capture read-only metadata of host /.l2s so we can assert vroot-ctl never mutates it."""
    if not os.path.isdir("/.l2s"):
        return None
    st = os.stat("/.l2s")
    entries = len(os.listdir("/.l2s"))
    return (st.st_dev, st.st_ino, st.st_mtime_ns, entries)


def assert_host_l2s_unchanged(before, phase):
    after = snapshot_host_l2s()
    assert after == before, f"Host /.l2s mutated during {phase}: before={before}, after={after}"


def make_rootfs_tar_gz(path, layout="flat", marker="v1", include_sibling_l2s=False):
    with tarfile.open(path, "w:gz") as tf:
        prefix = "containers/debian/rootfs/" if layout == "proot-distro" else ""

        def add_dir(rel):
            ti = tarfile.TarInfo(rel)
            ti.type = tarfile.DIRTYPE
            ti.mode = 0o755
            tf.addfile(ti)

        def add_file(rel, content, mode=0o644):
            data = content.encode("utf-8")
            ti = tarfile.TarInfo(rel)
            ti.size = len(data)
            ti.mode = mode
            tf.addfile(ti, io.BytesIO(data))

        if layout == "proot-distro":
            add_dir("containers")
            add_dir("containers/debian")
            add_dir("containers/debian/rootfs")
            if include_sibling_l2s:
                add_dir("containers/debian/.l2s")
                add_file("containers/debian/.l2s/sibling-hardlink-blob", "blob-data\n")

        add_dir(prefix + "usr")
        add_dir(prefix + "etc")
        add_dir(prefix + "bin")
        add_file(prefix + "bin/sh", "#!/bin/sh\n", mode=0o755)
        add_file(prefix + "etc/test-marker", marker + "\n")


def run_ctl(containers_dir, args, extra_env=None, stdin_bytes=None):
    env = os.environ.copy()
    env["VROOT_CONTAINERS_DIR"] = containers_dir
    if extra_env:
        env.update(extra_env)
    return subprocess.run(
        ["/bin/sh", VROOT_CTL] + args,
        env=env,
        input=stdin_bytes,
        capture_output=True,
    )


def seed_debian(container_dir, marker):
    rootfs = os.path.join(container_dir, "rootfs")
    os.makedirs(os.path.join(rootfs, "usr"), exist_ok=True)
    os.makedirs(os.path.join(rootfs, "etc"), exist_ok=True)
    os.makedirs(os.path.join(rootfs, "bin"), exist_ok=True)
    sh_path = os.path.join(rootfs, "bin", "sh")
    with open(sh_path, "w", encoding="utf-8") as f:
        f.write("#!/bin/sh\n")
    os.chmod(sh_path, 0o755)
    with open(os.path.join(rootfs, "etc", "test-marker"), "w", encoding="utf-8") as f:
        f.write(marker + "\n")


def main():
    # 1. POSIX syntax check
    subprocess.run(["sh", "-n", VROOT_CTL], check=True)

    # 2. Static audit: /.l2s merge MUST be guarded by /etc/vroot-rescue, /host-containers, and !/usr/lib/dpkg
    ctl_src = open(VROOT_CTL, "r", encoding="utf-8").read()
    assert not re.search(r'^\s*if\s+\[\s+-d\s+"?/\.l2s"?\s*\];\s*then', ctl_src, re.M), (
        "Unguarded /.l2s check found in rescue/vroot-ctl!"
    )
    assert '"/etc/vroot-rescue"' in ctl_src or "/etc/vroot-rescue" in ctl_src
    assert '"/host-containers"' in ctl_src
    assert '"/usr/lib/dpkg"' in ctl_src or "/usr/lib/dpkg" in ctl_src
    rescue_py_src = open(BUILD_RESCUE_PY, "r", encoding="utf-8").read()
    assert "etc/vroot-rescue" in rescue_py_src

    l2s_before = snapshot_host_l2s()
    tmp = tempfile.mkdtemp(prefix="vroot-ctl-safe-test-")
    try:
        containers = os.path.join(tmp, "containers")
        os.makedirs(containers, exist_ok=True)

        # 3. Flat rootfs import + verify /.l2s untouched and target .l2s empty
        tar_flat = os.path.join(tmp, "flat.tar.gz")
        make_rootfs_tar_gz(tar_flat, layout="flat", marker="FLAT_V1")
        r = run_ctl(containers, ["import", tar_flat], {"VROOT_STAGE_NAME": ".staging-import-flat-1"})
        assert r.returncode == 0, f"flat import failed: {r.stderr.decode()}"
        assert_host_l2s_unchanged(l2s_before, "flat import")
        marker = open(os.path.join(containers, "debian", "rootfs", "etc", "test-marker")).read().strip()
        assert marker == "FLAT_V1", f"unexpected marker: {marker}"
        assert os.listdir(os.path.join(containers, "debian", "rootfs", ".l2s")) == [], (
            "flat import unexpectedly populated target .l2s from outside staging"
        )
        assert not os.path.exists(os.path.join(containers, ".vroot-ctl.lock"))

        # 4. proot-distro layout import with sibling .l2s inside staging
        tar_pd = os.path.join(tmp, "proot-distro.tar.gz")
        make_rootfs_tar_gz(tar_pd, layout="proot-distro", marker="PD_V2", include_sibling_l2s=True)
        r = run_ctl(containers, ["import-stream", "proot-distro.tar.gz", tar_pd], {"VROOT_STAGE_NAME": ".staging-import-pd-2"})
        assert r.returncode == 0, f"proot-distro import-stream failed: {r.stderr.decode()}"
        assert_host_l2s_unchanged(l2s_before, "proot-distro import-stream")
        marker = open(os.path.join(containers, "debian", "rootfs", "etc", "test-marker")).read().strip()
        assert marker == "PD_V2", f"unexpected marker: {marker}"
        l2s_entries = os.listdir(os.path.join(containers, "debian", "rootfs", ".l2s"))
        assert l2s_entries == ["sibling-hardlink-blob"], f"expected sibling .l2s entry, got {l2s_entries}"

        # 4b. stdin ("-") streaming import
        tar_stdin = os.path.join(tmp, "stdin.tar.gz")
        make_rootfs_tar_gz(tar_stdin, layout="flat", marker="STDIN_V3")
        r = run_ctl(
            containers,
            ["import-stream", "stdin.tar.gz", "-"],
            {"VROOT_STAGE_NAME": ".staging-import-stdin-3"},
            stdin_bytes=open(tar_stdin, "rb").read(),
        )
        assert r.returncode == 0, f"stdin import-stream failed: {r.stderr.decode()}"
        assert_host_l2s_unchanged(l2s_before, "stdin import-stream")
        marker = open(os.path.join(containers, "debian", "rootfs", "etc", "test-marker")).read().strip()
        assert marker == "STDIN_V3", f"unexpected stdin marker: {marker}"

        # 4c. Truncated compressed archive stopping cleanly on a 512-byte tar boundary
        #     after valid usr/, etc/, bin/sh MUST fail and preserve existing STDIN_V3 container
        raw_tar_buf = io.BytesIO()
        with tarfile.open(fileobj=raw_tar_buf, mode="w") as tf:
            for dname in ("usr", "etc", "bin"):
                ti = tarfile.TarInfo(dname)
                ti.type = tarfile.DIRTYPE
                ti.mode = 0o755
                tf.addfile(ti)
            for rel, body, mode in (
                ("bin/sh", b"#!/bin/sh\n", 0o755),
                ("etc/test-marker", b"TRUNCATED_BAD\n", 0o644),
                ("usr/extra-payload", b"A" * 2048, 0o644),
            ):
                ti = tarfile.TarInfo(rel)
                ti.size = len(body)
                ti.mode = mode
                tf.addfile(ti, io.BytesIO(body))
        # Cut right before usr/extra-payload header (exact 512-byte tar boundary, no EOF blocks)
        raw_bytes = raw_tar_buf.getvalue()
        cut_offset = 512 * (3 + 1 + 1 + 1 + 1)  # 3 dir headers + 2 small files (header+block each)
        assert cut_offset < len(raw_bytes) and cut_offset % 512 == 0
        import zlib
        comp = zlib.compressobj(level=1, method=zlib.DEFLATED, wbits=16 + zlib.MAX_WBITS)
        truncated_gz = comp.compress(raw_bytes[:cut_offset]) + comp.flush(zlib.Z_SYNC_FLUSH)
        trunc_path = os.path.join(tmp, "truncated.tar.gz")
        with open(trunc_path, "wb") as f:
            f.write(truncated_gz)
        r = run_ctl(
            containers,
            ["import-stream", "truncated.tar.gz", trunc_path],
            {"VROOT_STAGE_NAME": ".staging-import-trunc-4"},
        )
        assert r.returncode != 0, "expected truncated compressed archive on 512B boundary to fail"
        marker = open(os.path.join(containers, "debian", "rootfs", "etc", "test-marker")).read().strip()
        assert marker == "STDIN_V3", f"truncated archive clobbered existing debian container: {marker}"

        # 4d. Incomplete SAF FIFO stream (missing VROOT_STREAM_DONE_FILE) on uncompressed .tar
        #     MUST abort before replacing existing debian container
        raw_uncomp_path = os.path.join(tmp, "partial.tar")
        with open(raw_uncomp_path, "wb") as f:
            f.write(raw_bytes[:cut_offset])
        missing_done = os.path.join(tmp, "import-99.fifo.ok")
        if os.path.exists(missing_done):
            os.unlink(missing_done)
        r = run_ctl(
            containers,
            ["import-stream", "partial.tar", raw_uncomp_path],
            {
                "VROOT_STAGE_NAME": ".staging-import-partial-5",
                "VROOT_STREAM_DONE_FILE": missing_done,
            },
        )
        assert r.returncode != 0, "expected missing VROOT_STREAM_DONE_FILE to abort import"
        marker = open(os.path.join(containers, "debian", "rootfs", "etc", "test-marker")).read().strip()
        assert marker == "STDIN_V3", f"incomplete SAF stream clobbered existing debian container: {marker}"

        # When VROOT_STREAM_DONE_FILE is present, import succeeds and cleans up the marker
        present_done = os.path.join(tmp, "import-100.fifo.ok")
        with open(present_done, "w", encoding="utf-8") as f:
            f.write("ok\n")
        r = run_ctl(
            containers,
            ["import-stream", "flat.tar.gz", tar_flat],
            {
                "VROOT_STAGE_NAME": ".staging-import-done-6",
                "VROOT_STREAM_DONE_FILE": present_done,
            },
        )
        assert r.returncode == 0, f"import with valid VROOT_STREAM_DONE_FILE failed: {r.stderr.decode()}"
        assert not os.path.exists(present_done), "VROOT_STREAM_DONE_FILE was not cleaned up"
        marker = open(os.path.join(containers, "debian", "rootfs", "etc", "test-marker")).read().strip()
        assert marker == "FLAT_V1", f"unexpected marker after done-file import: {marker}"

        # 5. Live lock blocks concurrent mutation; stale PID lock is reclaimed
        lock_dir = os.path.join(containers, ".vroot-ctl.lock")
        os.makedirs(lock_dir, exist_ok=True)
        with open(os.path.join(lock_dir, "pid"), "w", encoding="utf-8") as f:
            f.write(f"{os.getpid()}\n")
        r = run_ctl(containers, ["import", tar_flat])
        assert r.returncode != 0, "expected active lock to reject concurrent import"
        assert_host_l2s_unchanged(l2s_before, "active lock rejection")

        with open(os.path.join(lock_dir, "pid"), "w", encoding="utf-8") as f:
            f.write("99999999\n")
        r = run_ctl(containers, ["import", tar_flat])
        assert r.returncode == 0, f"expected stale lock reclamation to succeed: {r.stderr.decode()}"
        assert_host_l2s_unchanged(l2s_before, "stale lock reclamation")

        # 6. Interrupted swap recovery (roll-forward with .ready and rollback without .ready)
        shutil.rmtree(os.path.join(containers, "debian"))
        seed_debian(os.path.join(containers, "debian.old"), "OLD")
        seed_debian(os.path.join(containers, "debian.new"), "NEW_READY")
        with open(os.path.join(containers, "debian.new", ".ready"), "w", encoding="utf-8") as f:
            f.write("ok\n")
        # Trigger recover via remove-debian? Better: check status first, then a failing import or test helper.
        # Run a quick invalid import? No, run status doesn't recover, import recovers before swap.
        # Verify recover_interrupted_swap directly via POSIX sh sourcing? No, test via a tiny sh probe that sources nothing:
        # Actually importing a new archive recovers old swap and replaces with new; let's verify rollback/roll-forward
        # on an interrupted swap before an intentionally failing invalid archive so debian stays at recovered state!
        bad_tar = os.path.join(tmp, "invalid.tar.gz")
        with tarfile.open(bad_tar, "w:gz") as tf:
            data = b"not-a-rootfs\n"
            ti = tarfile.TarInfo("README.txt")
            ti.size = len(data)
            tf.addfile(ti, io.BytesIO(data))
        r = run_ctl(containers, ["import", bad_tar])
        assert r.returncode != 0, "expected invalid archive to fail"
        assert_host_l2s_unchanged(l2s_before, "roll-forward + invalid archive")
        marker = open(os.path.join(containers, "debian", "rootfs", "etc", "test-marker")).read().strip()
        assert marker == "NEW_READY", f"expected roll-forward to NEW_READY, got {marker}"
        assert not os.path.exists(os.path.join(containers, "debian", ".ready"))
        assert not os.path.exists(os.path.join(containers, ".vroot-ctl.lock"))

        # Rollback when debian.new lacks .ready
        shutil.rmtree(os.path.join(containers, "debian"))
        seed_debian(os.path.join(containers, "debian.old"), "OLD_SAFE")
        seed_debian(os.path.join(containers, "debian.new"), "INCOMPLETE_NEW")
        r = run_ctl(containers, ["import", bad_tar])
        assert r.returncode != 0
        assert_host_l2s_unchanged(l2s_before, "rollback + invalid archive")
        marker = open(os.path.join(containers, "debian", "rootfs", "etc", "test-marker")).read().strip()
        assert marker == "OLD_SAFE", f"expected rollback to OLD_SAFE, got {marker}"

        # 7. remove-debian cleans up container safely
        r = run_ctl(containers, ["remove-debian"])
        assert r.returncode == 0, f"remove-debian failed: {r.stderr.decode()}"
        assert not os.path.exists(os.path.join(containers, "debian"))
        assert_host_l2s_unchanged(l2s_before, "remove-debian")

        # 8. If rescue-rootfs.zip exists, verify sentinel etc/vroot-rescue is present
        if os.path.isfile(RESCUE_ZIP):
            with zipfile.ZipFile(RESCUE_ZIP, "r") as zf:
                names = set(zf.namelist())
                assert "etc/vroot-rescue" in names, "rescue-rootfs.zip missing etc/vroot-rescue sentinel!"
                assert zf.read("bin/vroot-ctl") == open(VROOT_CTL, "rb").read(), (
                    "rescue-rootfs.zip bin/vroot-ctl is stale vs rescue/vroot-ctl"
                )

        print("ALL VROOT-CTL SAFETY & E2E TESTS PASSED (host /.l2s untouched)")
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
        assert_host_l2s_unchanged(l2s_before, "cleanup")


if __name__ == "__main__":
    main()
