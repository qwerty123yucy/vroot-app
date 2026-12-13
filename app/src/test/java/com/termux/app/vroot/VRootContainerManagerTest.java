package com.termux.app.vroot;

import com.termux.shared.models.ExecutionCommand;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class VRootContainerManagerTest {

    private static File createTempDir(String prefix) throws IOException {
        File tmp = File.createTempFile(prefix, "");
        assertTrue(tmp.delete());
        assertTrue(tmp.mkdirs());
        return tmp;
    }

    private static void writeFile(File f, String content) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            assertTrue(parent.mkdirs());
        }
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void seedValidDebianContainer(File containerDir, String marker) throws IOException {
        File rootfs = new File(containerDir, "rootfs");
        assertTrue(new File(rootfs, "usr").mkdirs());
        assertTrue(new File(rootfs, "etc").mkdirs());
        writeFile(new File(rootfs, "bin/bash"), "#!/bin/sh\n");
        writeFile(new File(rootfs, "etc/test-marker"), marker);
    }

    private static String readSmallFile(File f) throws IOException {
        byte[] buf = new byte[128];
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
        }
    }

    @Test
    public void testSanitizeArchiveDisplayName() {
        assertEquals("debian-vroot.tar.zst", VRootContainerManager.sanitizeArchiveDisplayName("debian-vroot.tar.zst"));
        assertEquals("rootfs.tar.zst", VRootContainerManager.sanitizeArchiveDisplayName(null));
        assertEquals("rootfs.tar.zst", VRootContainerManager.sanitizeArchiveDisplayName("   "));
        assertEquals("dir_sub_file__name_.tar.gz",
            VRootContainerManager.sanitizeArchiveDisplayName("dir/sub\\file\r\nname\0.tar.gz"));
    }

    @Test
    public void testRescueStampMatchingApi24Safe() throws IOException {
        File rescueDir = createTempDir("vroot-rescue-test-");
        try {
            File busybox = new File(rescueDir, "rootfs/bin/busybox");
            writeFile(busybox, "bin");
            assertTrue(busybox.setExecutable(true));
            writeFile(new File(rescueDir, ".version"), "rescue-abc123\n");

            assertTrue(VRootContainerManager.isRescueStampMatching(rescueDir, "rescue-abc123"));
            assertFalse(VRootContainerManager.isRescueStampMatching(rescueDir, "rescue-other"));

            assertTrue(busybox.setExecutable(false));
            assertFalse(VRootContainerManager.isRescueStampMatching(rescueDir, "rescue-abc123"));
        } finally {
            VRootContainerManager.deleteRecursively(rescueDir);
        }
    }

    @Test
    public void testRecoverInterruptedSwapRollForward() throws IOException {
        File base = createTempDir("vroot-swap-fwd-");
        try {
            File debianOld = new File(base, "debian.old");
            File debianNew = new File(base, "debian.new");
            File staleStage = new File(base, ".staging-import-99");
            seedValidDebianContainer(debianOld, "OLD");
            seedValidDebianContainer(debianNew, "NEW");
            writeFile(new File(debianNew, ".ready"), "ok\n");
            writeFile(new File(staleStage, "leftover"), "tmp");

            VRootContainerManager.recoverInterruptedDebianSwap(base);

            File debian = new File(base, "debian");
            assertTrue(VRootContainerManager.isDebianRootfsValid(new File(debian, "rootfs")));
            assertEquals("NEW", readSmallFile(new File(debian, "rootfs/etc/test-marker")));
            assertFalse(new File(debian, ".ready").exists());
            assertFalse(debianOld.exists());
            assertFalse(debianNew.exists());
            assertFalse(staleStage.exists());
        } finally {
            VRootContainerManager.deleteRecursively(base);
        }
    }

    @Test
    public void testRecoverInterruptedSwapRollbackWhenNewIncomplete() throws IOException {
        File base = createTempDir("vroot-swap-rb-");
        try {
            File debianOld = new File(base, "debian.old");
            File debianNew = new File(base, "debian.new");
            seedValidDebianContainer(debianOld, "OLD");
            // debian.new exists without .ready marker (interrupted before ready commit)
            seedValidDebianContainer(debianNew, "PARTIAL");

            VRootContainerManager.recoverInterruptedDebianSwap(base);

            File debian = new File(base, "debian");
            assertTrue(VRootContainerManager.isDebianRootfsValid(new File(debian, "rootfs")));
            assertEquals("OLD", readSmallFile(new File(debian, "rootfs/etc/test-marker")));
            assertFalse(debianOld.exists());
            assertFalse(debianNew.exists());
        } finally {
            VRootContainerManager.deleteRecursively(base);
        }
    }

    @Test
    public void testRecoverRespectsLiveExternalLockAndReclaimsStaleLock() throws IOException {
        File base = createTempDir("vroot-swap-lock-");
        try {
            File debianOld = new File(base, "debian.old");
            File staleStage = new File(base, ".staging-import-live");
            File lockDir = new File(base, ".vroot-ctl.lock");
            seedValidDebianContainer(debianOld, "OLD");
            writeFile(new File(staleStage, "part"), "in-progress");

            // Use current JVM PID (guaranteed alive under /proc/<pid>)
            String selfPid = new File("/proc/self").getCanonicalFile().getName();
            writeFile(new File(lockDir, "pid"), selfPid + "\n");

            VRootContainerManager.recoverInterruptedDebianSwap(base);
            // Must not disturb live external operation
            assertTrue(lockDir.isDirectory());
            assertTrue(staleStage.isDirectory());
            assertFalse(new File(base, "debian").exists());

            // Replace with dead PID -> lock should be reclaimed and container rolled back
            writeFile(new File(lockDir, "pid"), "99999999\n");
            VRootContainerManager.recoverInterruptedDebianSwap(base);
            assertFalse(lockDir.exists());
            assertFalse(staleStage.exists());
            assertTrue(VRootContainerManager.isDebianRootfsValid(new File(base, "debian/rootfs")));
        } finally {
            VRootContainerManager.deleteRecursively(base);
        }
    }

    @Test
    public void testContainerMutationLockAndSessionClassification() {
        assertFalse(VRootContainerManager.isContainerMutationRunning());
        assertTrue(VRootContainerManager.tryBeginBackgroundContainerMutation());
        try {
            assertTrue(VRootContainerManager.isContainerMutationRunning());
            assertFalse(VRootContainerManager.tryBeginBackgroundContainerMutation());
        } finally {
            VRootContainerManager.endBackgroundContainerMutation();
        }
        assertFalse(VRootContainerManager.isContainerMutationRunning());

        String debianRootfs = "/data/user/0/com.vroot.app/files/containers/debian/rootfs";
        String rescueRootfs = "/data/user/0/com.vroot.app/files/containers/rescue/rootfs";
        ExecutionCommand debianCmd = new ExecutionCommand(
            1, "/lib/libvroot.so", new String[]{"-l", "-r", debianRootfs, "--", "/bin/bash"}, null, "/", false, false);
        ExecutionCommand rescueCmd = new ExecutionCommand(
            2, "/lib/libvroot.so", new String[]{"-l", "-r", rescueRootfs, "--", "/bin/sh"}, null, "/", false, false);
        ExecutionCommand hostCmd = new ExecutionCommand(
            3, "/system/bin/sh", null, null, "/", false, true);

        assertTrue(VRootContainerManager.isDebianSessionCommand(debianCmd, debianRootfs));
        assertFalse(VRootContainerManager.isDebianSessionCommand(rescueCmd, debianRootfs));
        assertFalse(VRootContainerManager.isDebianSessionCommand(hostCmd, debianRootfs));

        String s1 = VRootContainerManager.allocateStagingDirName();
        String s2 = VRootContainerManager.allocateStagingDirName();
        assertTrue(s1.startsWith(".staging-import-"));
        assertTrue(s2.startsWith(".staging-import-"));
        assertNotEquals(s1, s2);
    }

    @Test
    public void testFormatProgressSummaryKnownAndUnknownTotal() {
        long total = 40L * 1024L * 1024L;
        assertEquals("0% (0.0 / 40.0 MiB)", VRootContainerManager.formatProgressSummary(0L, total));
        assertEquals("50% (20.0 / 40.0 MiB)", VRootContainerManager.formatProgressSummary(total / 2L, total));
        assertEquals("100% (40.0 / 40.0 MiB)", VRootContainerManager.formatProgressSummary(total, total));
        assertEquals("100% (41.0 / 40.0 MiB)", VRootContainerManager.formatProgressSummary(total + 1024L * 1024L, total));
        assertEquals("12.5 MiB extracted", VRootContainerManager.formatProgressSummary((long) (12.5 * 1024 * 1024), -1L));
    }

    @Test
    public void testSeedResetNotExposedAsExternalIntentExtra() throws Exception {
        Class<?> activityCls = Class.forName("com.termux.app.TermuxActivity", false,
            VRootContainerManagerTest.class.getClassLoader());
        boolean foundResetExtra = false;
        java.lang.reflect.Field gateField = null;
        for (java.lang.reflect.Field f : activityCls.getDeclaredFields()) {
            if ("EXTRA_TRIGGER_RESET_SEED_DEBIAN".equals(f.getName())) {
                foundResetExtra = true;
            } else if ("sPendingConfirmedSeedReset".equals(f.getName())) {
                gateField = f;
            }
        }
        assertFalse("External Intent extra EXTRA_TRIGGER_RESET_SEED_DEBIAN must not exist", foundResetExtra);
        assertNotNull("In-process confirmation gate sPendingConfirmedSeedReset must exist", gateField);
        gateField.setAccessible(true);
        Object gate = gateField.get(null);
        assertTrue(gate instanceof java.util.concurrent.atomic.AtomicBoolean);
        assertFalse(((java.util.concurrent.atomic.AtomicBoolean) gate).get());
    }

    @Test
    public void testInstallBundledSeedDebianRespectsUnifiedMutationLock() throws Exception {
        assertTrue(VRootContainerManager.tryBeginBackgroundContainerMutation());
        try {
            VRootContainerManager.installBundledSeedDebian(null, true, null);
            fail("Expected IllegalStateException when container mutation is already active");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("already in progress"));
        } finally {
            VRootContainerManager.endBackgroundContainerMutation();
        }
        assertFalse(VRootContainerManager.isContainerMutationRunning());
    }

    @Test
    public void testResolveGuestCwdStripsHostRootfsAndShmPrefixes() throws Exception {
        File root = createTempDir("vroot-cwd-test-");
        try {
            // Simulate /data/data/<pkg>/files symlink -> /data/user/0/<pkg>/files
            File userZeroFiles = new File(root, "user_0/com.vroot.app/files");
            File legacyPkgDir = new File(root, "data/com.vroot.app");
            assertTrue(userZeroFiles.mkdirs());
            assertTrue(legacyPkgDir.mkdirs());
            File symlinkFiles = new File(legacyPkgDir, "files");
            java.nio.file.Files.createSymbolicLink(symlinkFiles.toPath(), userZeroFiles.toPath());

            File debianContainer = new File(symlinkFiles, "containers/debian");
            File debianRootfs = new File(debianContainer, "rootfs");
            File varLog = new File(userZeroFiles, "containers/debian/rootfs/var/log");
            File rootProj = new File(userZeroFiles, "containers/debian/rootfs/root/proj");
            File shmWork = new File(userZeroFiles, "containers/debian/shm/sub");
            File rescueEtc = new File(userZeroFiles, "containers/rescue/rootfs/etc");
            assertTrue(varLog.mkdirs());
            assertTrue(rootProj.mkdirs());
            assertTrue(shmWork.mkdirs());
            assertTrue(rescueEtc.mkdirs());

            // 1. Canonical host /proc/<pid>/cwd inside debian/rootfs -> guest path
            assertEquals("/var/log", VRootContainerManager.resolveGuestCwd(debianRootfs, varLog.getCanonicalPath()));
            assertEquals("/", VRootContainerManager.resolveGuestCwd(debianRootfs, debianRootfs.getCanonicalPath()));

            // 2. Direct guest path -> preserved when directory exists inside rootfs
            assertEquals("/root/proj", VRootContainerManager.resolveGuestCwd(debianRootfs, "/root/proj"));
            assertEquals("/root", VRootContainerManager.resolveGuestCwd(debianRootfs, "/nonexistent"));

            // 3. Bound <container>/shm host path -> /dev/shm/...
            assertEquals("/dev/shm/sub", VRootContainerManager.resolveGuestCwd(debianRootfs, shmWork.getCanonicalPath()));

            // 4. Unrelated host /data/... path (or outer subreaper filesDir) -> falls back to /root
            assertEquals("/root", VRootContainerManager.resolveGuestCwd(debianRootfs, "/data/user/0/com.vroot.app/files"));
        } finally {
            VRootContainerManager.deleteRecursively(root);
        }
    }
}
