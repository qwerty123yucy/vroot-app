package com.termux.app.vroot;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.system.Os;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.shared.models.ExecutionCommand;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.theme.TermuxThemeUtils;
import com.termux.terminal.TerminalSession;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Self-contained container directory & command manager for standalone {@code vroot}.
 *
 * <p>All container execution goes directly through {@code <nativeLibraryDir>/libvroot.so}
 * ({@code apk_data_file}), requiring zero API 28 {@code app_data_file} {@code execve} exemptions,
 * zero Termux Bionic bootstrap, and zero storage permissions (SAF FIFO streaming).
 */
public final class VRootContainerManager {

    public enum SessionMode {
        AUTO_OR_DEBIAN,
        RESCUE,
        HOST_SH
    }

    public interface ProgressListener {
        void onProgress(long bytesDone, long totalBytes);
    }

    private static final String LOG_TAG = "VRootContainerManager";
    private static final String RESCUE_ASSET_NAME = "rescue-rootfs.zip";
    private static final String RESCUE_STAMP_ASSET_NAME = "rescue-rootfs.sha256";
    public static final String SEED_DEBIAN_ASSET_NAME = "debian-seed-arm64.tar.zst";
    public static final String SEED_DEBIAN_STAMP_ASSET_NAME = "debian-seed-arm64.sha256";
    private static final String VROOT_CTL_LOCK_NAME = ".vroot-ctl.lock";
    private static final AtomicInteger IMPORT_SEQ = new AtomicInteger(1);
    private static final AtomicBoolean CONTAINER_MUTATION_ACTIVE = new AtomicBoolean(false);
    @Nullable
    private static volatile WeakReference<TerminalSession> sActiveImportSession;

    private VRootContainerManager() {
    }

    private static boolean isImportSessionStillRunning() {
        WeakReference<TerminalSession> ref = sActiveImportSession;
        if (ref == null) {
            return false;
        }
        TerminalSession session = ref.get();
        if (session == null || !session.isRunning()) {
            sActiveImportSession = null;
            return false;
        }
        return true;
    }

    /** Returns {@code true} if a container import or reset is currently running in this process. */
    public static boolean isContainerMutationRunning() {
        return CONTAINER_MUTATION_ACTIVE.get() || isImportSessionStillRunning();
    }

    /** Claims exclusive in-process ownership for a background container install/reset operation. */
    public static boolean tryBeginBackgroundContainerMutation() {
        if (isImportSessionStillRunning()) {
            return false;
        }
        return CONTAINER_MUTATION_ACTIVE.compareAndSet(false, true);
    }

    /** Releases exclusive in-process ownership previously acquired via {@link #tryBeginBackgroundContainerMutation()}. */
    public static void endBackgroundContainerMutation() {
        CONTAINER_MUTATION_ACTIVE.set(false);
    }

    /** Tracks the active interactive SAF import session so concurrent imports/resets are blocked. */
    public static void registerActiveImportSession(@Nullable TerminalSession session) {
        sActiveImportSession = (session != null) ? new WeakReference<>(session) : null;
    }

    /** Returns {@code true} if {@code cmd} launches a session against {@code debianRootfsPath}. */
    public static boolean isDebianSessionCommand(@Nullable ExecutionCommand cmd,
                                                 @NonNull String debianRootfsPath) {
        if (cmd == null || cmd.arguments == null) {
            return false;
        }
        String[] args = cmd.arguments;
        for (int i = 0; i + 1 < args.length; i++) {
            if ("-r".equals(args[i]) && debianRootfsPath.equals(args[i + 1])) {
                return true;
            }
        }
        return false;
    }

    @NonNull
    public static String allocateStagingDirName() {
        return ".staging-import-" + IMPORT_SEQ.getAndIncrement() + "-" + System.currentTimeMillis();
    }

    @NonNull
    public static String getVrootBinaryPath(@NonNull Context context) {
        return new File(context.getApplicationInfo().nativeLibraryDir, "libvroot.so").getAbsolutePath();
    }

    @NonNull
    public static File getContainersBaseDir(@NonNull Context context) {
        return new File(context.getFilesDir(), "containers");
    }

    @NonNull
    public static File getDebianContainerDir(@NonNull Context context) {
        return new File(getContainersBaseDir(context), "debian");
    }

    @NonNull
    public static File getDebianRootfsDir(@NonNull Context context) {
        return new File(getDebianContainerDir(context), "rootfs");
    }

    @NonNull
    public static File getRescueContainerDir(@NonNull Context context) {
        return new File(getContainersBaseDir(context), "rescue");
    }

    @NonNull
    public static File getRescueRootfsDir(@NonNull Context context) {
        return new File(getRescueContainerDir(context), "rootfs");
    }

    @NonNull
    public static File getHostTmpDir(@NonNull Context context) {
        File tmp = new File(context.getFilesDir(), "tmp");
        if (!tmp.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            tmp.mkdirs();
        }
        return tmp;
    }

    public static boolean isDebianRootfsValid(@NonNull File rootfs) {
        if (!new File(rootfs, "usr").isDirectory() || !new File(rootfs, "etc").isDirectory()) {
            return false;
        }
        return new File(rootfs, "bin/bash").exists()
            || new File(rootfs, "usr/bin/bash").exists()
            || new File(rootfs, "bin/sh").exists()
            || new File(rootfs, "usr/bin/sh").exists();
    }

    private static boolean isExternalContainerLockAlive(@NonNull File lockDir) {
        if (!lockDir.isDirectory()) {
            return false;
        }
        File pidFile = new File(lockDir, "pid");
        if (!pidFile.isFile()) {
            // Lock directory was just created or crashed before writing PID: treat as active if very fresh
            return (System.currentTimeMillis() - lockDir.lastModified()) < 5000L;
        }
        try (FileInputStream in = new FileInputStream(pidFile)) {
            byte[] buf = new byte[32];
            int n = in.read(buf);
            if (n <= 0) return false;
            int pid = Integer.parseInt(new String(buf, 0, n, StandardCharsets.UTF_8).trim());
            if (pid <= 0) return false;
            try {
                Os.kill(pid, 0);
                return true;
            } catch (android.system.ErrnoException e) {
                return e.errno != android.system.OsConstants.ESRCH;
            } catch (RuntimeException stubEx) {
                return new File("/proc/" + pid).exists();
            }
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Completes or rolls back a Debian container swap interrupted by crash/power loss between
     * {@code mv debian debian.old} and {@code mv debian.new debian}, and cleans stale leftovers
     * once a valid {@code debian/rootfs} is in place.
     */
    public static synchronized void recoverInterruptedDebianSwap(@NonNull File containersBaseDir) {
        if (!containersBaseDir.isDirectory() || isContainerMutationRunning()) {
            return;
        }
        File lockDir = new File(containersBaseDir, VROOT_CTL_LOCK_NAME);
        if (lockDir.exists()) {
            if (isExternalContainerLockAlive(lockDir)) {
                return;
            }
            deleteRecursively(lockDir);
        }

        File debianDir = new File(containersBaseDir, "debian");
        File debianRootfs = new File(debianDir, "rootfs");
        File debianNew = new File(containersBaseDir, "debian.new");
        File debianOld = new File(containersBaseDir, "debian.old");

        if (!isDebianRootfsValid(debianRootfs)) {
            File readyMarker = new File(debianNew, ".ready");
            if (readyMarker.isFile() && isDebianRootfsValid(new File(debianNew, "rootfs"))) {
                if (debianDir.exists()) {
                    deleteRecursively(debianDir);
                }
                if (debianNew.renameTo(debianDir)) {
                    //noinspection ResultOfMethodCallIgnored
                    new File(debianDir, ".ready").delete();
                }
            } else if (isDebianRootfsValid(new File(debianOld, "rootfs"))) {
                if (debianDir.exists()) {
                    deleteRecursively(debianDir);
                }
                //noinspection ResultOfMethodCallIgnored
                debianOld.renameTo(debianDir);
            }
        }

        if (isDebianRootfsValid(debianRootfs)) {
            if (debianOld.exists()) deleteRecursively(debianOld);
            if (debianNew.exists()) deleteRecursively(debianNew);
        } else if (debianNew.exists() && !new File(debianNew, ".ready").isFile()) {
            deleteRecursively(debianNew);
        }

        File[] children = containersBaseDir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.getName().startsWith(".staging-import")) {
                    deleteRecursively(child);
                }
            }
        }
    }

    public static boolean isDebianInstalled(@NonNull Context context) {
        File base = getContainersBaseDir(context);
        File rootfs = getDebianRootfsDir(context);
        if (!isDebianRootfsValid(rootfs)
            || new File(base, "debian.new").exists()
            || new File(base, "debian.old").exists()) {
            recoverInterruptedDebianSwap(base);
        }
        return isDebianRootfsValid(rootfs);
    }

    public static boolean hasBundledSeedDebian(@NonNull Context context) {
        try (InputStream ignored = context.getAssets().open(SEED_DEBIAN_ASSET_NAME)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public static long getBundledSeedDebianSize(@NonNull Context context) {
        try (AssetFileDescriptor afd = context.getAssets().openFd(SEED_DEBIAN_ASSET_NAME)) {
            long len = afd.getLength();
            return len > 0 ? len : -1L;
        } catch (IOException e) {
            return -1L;
        }
    }

    public static boolean needsSeedDebianInstall(@NonNull Context context) {
        return hasBundledSeedDebian(context) && !isDebianInstalled(context);
    }

    @NonNull
    public static String formatProgressSummary(long bytesDone, long totalBytes) {
        double doneMb = bytesDone / (1024.0 * 1024.0);
        if (totalBytes > 0) {
            int pct = (int) Math.min(100L, Math.max(0L, (bytesDone * 100L) / totalBytes));
            double totalMb = totalBytes / (1024.0 * 1024.0);
            return String.format(Locale.US, "%d%% (%.1f / %.1f MiB)", pct, doneMb, totalMb);
        }
        return String.format(Locale.US, "%.1f MiB extracted", doneMb);
    }

    /**
     * Streams the bundled {@code assets/debian-seed-arm64.tar.zst} archive directly from
     * {@link android.content.res.AssetManager} into {@code libvroot.so --strict-id0 -l} running
     * {@code /bin/vroot-ctl import-stream <name> -} over stdin (zero extra disk copy, zero FIFO deadlock).
     *
     * @param forceOverwrite If {@code false}, returns immediately when Debian is already installed.
     */
    public static void installBundledSeedDebian(@NonNull Context context,
                                                boolean forceOverwrite,
                                                @Nullable ProgressListener listener) throws Exception {
        if (isContainerMutationRunning()) {
            throw new IllegalStateException("Another container import or reset is already in progress.");
        }
        ensureInitialized(context);
        if (!tryBeginBackgroundContainerMutation()) {
            throw new IllegalStateException("Another container import or reset is already in progress.");
        }
        File stageDir = null;
        File hostDone = null;
        try {
            if (!forceOverwrite && isDebianInstalled(context)) {
                return;
            }
            if (!hasBundledSeedDebian(context)) {
                throw new IOException("Built-in seed Debian asset is not bundled in this build.");
            }

            long totalBytes = getBundledSeedDebianSize(context);
            File rescueDir = getRescueContainerDir(context);
            File rescueRootfs = getRescueRootfsDir(context);
            ensureContainerAuxDirs(rescueDir);

            int seq = IMPORT_SEQ.getAndIncrement();
            String doneName = "seed-install-" + seq + ".ok";
            hostDone = new File(getHostTmpDir(context), doneName);
            if (hostDone.exists()) {
                //noinspection ResultOfMethodCallIgnored
                hostDone.delete();
            }

            String stageName = allocateStagingDirName();
            stageDir = new File(getContainersBaseDir(context), stageName);
            File stageL2s = new File(stageDir, ".l2s");
            if (!stageL2s.isDirectory()) {
                //noinspection ResultOfMethodCallIgnored
                stageL2s.mkdirs();
            }

            List<String> cmd = new ArrayList<>(40);
            cmd.add(getVrootBinaryPath(context));
            cmd.add("--kill-on-exit");
            cmd.add("--strict-id0");
            cmd.add("-l");
            cmd.add("-r");
            cmd.add(rescueRootfs.getAbsolutePath());
            cmd.add("-w");
            cmd.add("/root");
            cmd.add("-b");
            cmd.add("/sys:/sys");
            cmd.add("-b");
            cmd.add(new File(rescueDir, "sysdata/sys_empty").getAbsolutePath() + ":/sys/fs/selinux");
            cmd.add("-b");
            cmd.add("/dev/urandom:/dev/random");
            cmd.add("-b");
            cmd.add(new File(rescueDir, "shm").getAbsolutePath() + ":/dev/shm");
            cmd.add("-b");
            cmd.add(getContainersBaseDir(context).getAbsolutePath() + ":/host-containers");
            cmd.add("-b");
            cmd.add(getHostTmpDir(context).getAbsolutePath() + ":/host-tmp");
            cmd.add("--clean-env");
            cmd.add("-E");
            cmd.add("HOME=/root");
            cmd.add("-E");
            cmd.add("USER=root");
            cmd.add("-E");
            cmd.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
            cmd.add("-E");
            cmd.add("LANG=C.UTF-8");
            cmd.add("-E");
            cmd.add("TZ=" + resolveHostTimezone());
            cmd.add("-E");
            cmd.add("PROOT_L2S_DIR=" + stageL2s.getAbsolutePath());
            cmd.add("-E");
            cmd.add("VROOT_STAGE_NAME=" + stageName);
            cmd.add("-E");
            cmd.add("VROOT_STREAM_DONE_FILE=/host-tmp/" + doneName);
            cmd.add("--");
            cmd.add("/bin/vroot-ctl");
            cmd.add("import-stream");
            cmd.add(SEED_DEBIAN_ASSET_NAME);
            cmd.add("-");

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(context.getFilesDir());
            pb.redirectErrorStream(true);
            Process proc = pb.start();

            final StringBuilder logTail = new StringBuilder();
            Thread logDrain = new Thread(() -> {
                byte[] lbuf = new byte[4096];
                try (InputStream err = proc.getInputStream()) {
                    int n;
                    while ((n = err.read(lbuf)) != -1) {
                        String chunk = new String(lbuf, 0, n, StandardCharsets.UTF_8);
                        synchronized (logTail) {
                            logTail.append(chunk);
                            if (logTail.length() > 4096) {
                                logTail.delete(0, logTail.length() - 4096);
                            }
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "vroot-seed-log-drain");
            logDrain.setDaemon(true);
            logDrain.start();

            long written = 0L;
            IOException streamError = null;
            if (listener != null) {
                listener.onProgress(0L, totalBytes);
            }
            try (InputStream assetIn = context.getAssets().open(SEED_DEBIAN_ASSET_NAME);
                 OutputStream procIn = proc.getOutputStream()) {
                byte[] buf = new byte[256 * 1024];
                long lastNotifyMs = 0L;
                int n;
                while ((n = assetIn.read(buf)) != -1) {
                    procIn.write(buf, 0, n);
                    written += n;
                    if (listener != null) {
                        long now = System.currentTimeMillis();
                        if (now - lastNotifyMs >= 64L || (totalBytes > 0 && written >= totalBytes)) {
                            lastNotifyMs = now;
                            listener.onProgress(written, totalBytes);
                        }
                    }
                }
                procIn.flush();
                //noinspection ResultOfMethodCallIgnored
                hostDone.createNewFile();
            } catch (IOException e) {
                streamError = e;
            }

            int rc = proc.waitFor();
            try {
                logDrain.join(5000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }

            String diag;
            synchronized (logTail) {
                diag = logTail.toString().trim();
            }
            if (rc != 0 || !isDebianInstalled(context)) {
                String msg = "Seed Debian extraction failed (exit=" + rc + ")";
                if (streamError != null) {
                    msg += ": " + streamError.getMessage();
                }
                if (!diag.isEmpty()) {
                    msg += "\n" + diag;
                }
                throw new IOException(msg);
            }
            if (streamError != null) {
                throw streamError;
            }

            ensureContainerAuxDirs(getDebianContainerDir(context));
            if (listener != null) {
                listener.onProgress(totalBytes > 0 ? totalBytes : written, totalBytes);
            }
            Logger.logInfo(LOG_TAG, "Installed bundled seed Debian rootfs (" + written + " bytes streamed)");
        } finally {
            if (hostDone != null && hostDone.exists()) {
                //noinspection ResultOfMethodCallIgnored
                hostDone.delete();
            }
            if (stageDir != null && stageDir.exists()) {
                deleteRecursively(stageDir);
            }
            endBackgroundContainerMutation();
        }
    }

    @NonNull
    private static String readExpectedRescueStamp(@NonNull Context context) {
        try (InputStream in = context.getAssets().open(RESCUE_STAMP_ASSET_NAME)) {
            byte[] buf = new byte[128];
            int n = in.read(buf);
            if (n > 0) {
                String stamp = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
                if (!stamp.isEmpty()) return stamp;
            }
        } catch (Exception ignored) {
        }
        return "vroot-rescue-fallback";
    }

    /** API-24-safe stamp check using {@link FileInputStream} (no API 26 {@code java.nio.file} dependency). */
    public static boolean isRescueStampMatching(@NonNull File rescueDir, @NonNull String expectedStamp) {
        File rootfs = new File(rescueDir, "rootfs");
        File stamp = new File(rescueDir, ".version");
        if (!stamp.isFile() || !new File(rootfs, "bin/busybox").canExecute()) {
            return false;
        }
        try (InputStream in = new FileInputStream(stamp)) {
            byte[] buf = new byte[128];
            int n = in.read(buf);
            if (n <= 0) return false;
            String ver = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
            return expectedStamp.equals(ver);
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isRescueInstalled(@NonNull Context context) {
        return isRescueStampMatching(getRescueContainerDir(context), readExpectedRescueStamp(context));
    }

    /**
     * Unpacks the minimal (~1.3 MB) static rescue rootfs ({@code busybox} + {@code zstdcat} +
     * {@code vroot-ctl}) on first launch using pure Java I/O + {@link Os#symlink}.
     */
    public static synchronized void ensureInitialized(@NonNull Context context) throws Exception {
        // Ensure standard home/config dirs exist for termux.properties, colors.properties, font.ttf
        //noinspection ResultOfMethodCallIgnored
        TermuxConstants.TERMUX_HOME_DIR.mkdirs();
        //noinspection ResultOfMethodCallIgnored
        TermuxConstants.TERMUX_DATA_HOME_DIR.mkdirs();
        //noinspection ResultOfMethodCallIgnored
        TermuxConstants.TERMUX_CONFIG_HOME_DIR.mkdirs();
        getHostTmpDir(context);
        recoverInterruptedDebianSwap(getContainersBaseDir(context));

        if (isRescueInstalled(context)) {
            ensureContainerAuxDirs(getRescueContainerDir(context));
            if (isDebianInstalled(context)) {
                ensureContainerAuxDirs(getDebianContainerDir(context));
            }
            return;
        }

        File rescueDir = getRescueContainerDir(context);
        File rootfsFinal = getRescueRootfsDir(context);
        File rootfsStage = new File(rescueDir, "rootfs.staging");
        deleteRecursively(rootfsStage);
        if (!rootfsStage.mkdirs() && !rootfsStage.isDirectory()) {
            throw new IOException("Cannot create staging directory: " + rootfsStage);
        }

        List<String[]> symlinks = new ArrayList<>(300);
        byte[] buffer = new byte[16384];

        try (InputStream rawIn = context.getAssets().open(RESCUE_ASSET_NAME);
             ZipInputStream zin = new ZipInputStream(rawIn)) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                String name = entry.getName();
                if ("SYMLINKS.txt".equals(name)) {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(zin, StandardCharsets.UTF_8));
                    String line;
                    while ((line = reader.readLine()) != null) {
                        int sep = line.indexOf("<-");
                        if (sep <= 0) continue;
                        String linkTarget = line.substring(0, sep);
                        String relLinkPath = line.substring(sep + 2);
                        symlinks.add(new String[]{linkTarget, relLinkPath});
                    }
                    continue;
                }

                File dst = new File(rootfsStage, name);
                if (entry.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    dst.mkdirs();
                    continue;
                }
                File parent = dst.getParentFile();
                if (parent != null && !parent.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                try (FileOutputStream out = new FileOutputStream(dst)) {
                    int r;
                    while ((r = zin.read(buffer)) != -1) {
                        out.write(buffer, 0, r);
                    }
                }
                if (name.startsWith("bin/") || name.startsWith("sbin/") || name.startsWith("usr/bin/")) {
                    //noinspection OctalInteger
                    Os.chmod(dst.getAbsolutePath(), 0755);
                } else {
                    //noinspection OctalInteger
                    Os.chmod(dst.getAbsolutePath(), 0644);
                }
            }
        }

        for (String[] pair : symlinks) {
            File linkFile = new File(rootfsStage, pair[1]);
            File parent = linkFile.getParentFile();
            if (parent != null && !parent.isDirectory()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            Os.symlink(pair[0], linkFile.getAbsolutePath());
        }

        //noinspection ResultOfMethodCallIgnored
        new File(rootfsStage, "root").mkdirs();
        //noinspection ResultOfMethodCallIgnored
        new File(rootfsStage, "tmp").mkdirs();
        //noinspection ResultOfMethodCallIgnored
        new File(rootfsStage, "proc").mkdirs();
        //noinspection ResultOfMethodCallIgnored
        new File(rootfsStage, "sys").mkdirs();
        //noinspection ResultOfMethodCallIgnored
        new File(rootfsStage, "dev").mkdirs();
        //noinspection ResultOfMethodCallIgnored
        new File(rootfsStage, ".l2s").mkdirs();
        //noinspection OctalInteger
        Os.chmod(new File(rootfsStage, "tmp").getAbsolutePath(), 01777);

        ensureContainerAuxDirs(rescueDir);
        deleteRecursively(rootfsFinal);
        if (!rootfsStage.renameTo(rootfsFinal)) {
            throw new IOException("Failed to activate rescue rootfs at " + rootfsFinal);
        }

        File stamp = new File(rescueDir, ".version");
        try (FileOutputStream out = new FileOutputStream(stamp)) {
            out.write(readExpectedRescueStamp(context).getBytes(StandardCharsets.UTF_8));
        }
        Logger.logInfo(LOG_TAG, "Initialized standalone rescue rootfs at " + rootfsFinal);
    }

    public static void ensureContainerAuxDirs(@NonNull File containerDir) {
        File shm = new File(containerDir, "shm");
        File sysEmpty = new File(containerDir, "sysdata/sys_empty");
        //noinspection ResultOfMethodCallIgnored
        shm.mkdirs();
        //noinspection ResultOfMethodCallIgnored
        sysEmpty.mkdirs();
        try {
            //noinspection OctalInteger
            Os.chmod(shm.getAbsolutePath(), 01777);
            //noinspection OctalInteger
            Os.chmod(sysEmpty.getAbsolutePath(), 0755);
        } catch (Exception ignored) {
        }
    }

    @NonNull
    public static ExecutionCommand buildSessionExecutionCommand(@NonNull Context context,
                                                                int executionId,
                                                                @NonNull SessionMode mode,
                                                                @Nullable String requestedGuestCwd) {
        String hostWorkDir = context.getFilesDir().getAbsolutePath();

        if (mode == SessionMode.HOST_SH) {
            return new ExecutionCommand(executionId, "/system/bin/sh", null, null, hostWorkDir, false, true);
        }

        boolean useDebian = (mode == SessionMode.AUTO_OR_DEBIAN) && isDebianInstalled(context);
        File containerDir = useDebian ? getDebianContainerDir(context) : getRescueContainerDir(context);
        File rootfsDir = new File(containerDir, "rootfs");
        ensureContainerAuxDirs(containerDir);

        File l2sDir = new File(rootfsDir, ".l2s");
        if (!l2sDir.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            l2sDir.mkdirs();
        }

        String guestCwd = resolveGuestCwd(rootfsDir, requestedGuestCwd);
        String guestShell = useDebian ? resolveDebianShell(rootfsDir) : "/bin/sh";
        String guestLang = useDebian ? resolveDebianLocale(rootfsDir) : "C.UTF-8";
        String tz = resolveHostTimezone();
        String colorFgBg = TermuxThemeUtils.isDarkThemeActive(context) ? "15;0" : "0;15";

        List<String> args = new ArrayList<>(36);
        args.add("--kill-on-exit");
        args.add("--strict-id0");
        args.add("-l");
        args.add("-r");
        args.add(rootfsDir.getAbsolutePath());
        args.add("-w");
        args.add(guestCwd);
        args.add("-b");
        args.add("/sys:/sys");
        args.add("-b");
        args.add(new File(containerDir, "sysdata/sys_empty").getAbsolutePath() + ":/sys/fs/selinux");
        args.add("-b");
        args.add("/dev/urandom:/dev/random");
        args.add("-b");
        args.add(new File(containerDir, "shm").getAbsolutePath() + ":/dev/shm");

        if (!useDebian) {
            args.add("-b");
            args.add(getContainersBaseDir(context).getAbsolutePath() + ":/host-containers");
            args.add("-b");
            args.add(getHostTmpDir(context).getAbsolutePath() + ":/host-tmp");
        }

        args.add("--clean-env");
        args.add("-E");
        args.add("HOME=/root");
        args.add("-E");
        args.add("USER=root");
        args.add("-E");
        args.add("LOGNAME=root");
        args.add("-E");
        args.add("SHELL=" + guestShell);
        args.add("-E");
        args.add("TERM=xterm-256color");
        args.add("-E");
        args.add("COLORTERM=truecolor");
        args.add("-E");
        args.add("COLORFGBG=" + colorFgBg);
        args.add("-E");
        args.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        args.add("-E");
        args.add("LANG=" + guestLang);
        args.add("-E");
        args.add("TZ=" + tz);
        args.add("-E");
        args.add("PROOT_L2S_DIR=" + l2sDir.getAbsolutePath());
        args.add("--");
        args.add(guestShell);
        args.add("-l");

        return new ExecutionCommand(
            executionId,
            getVrootBinaryPath(context),
            args.toArray(new String[0]),
            null,
            hostWorkDir,
            false,
            false
        );
    }

    /**
     * Prepares a zero-copy FIFO and returns an {@link ExecutionCommand} that streams an archive
     * selected via SAF ({@link android.content.Intent#ACTION_OPEN_DOCUMENT}) directly into
     * {@code libvroot.so --strict-id0 -l} running {@code vroot-ctl import-stream}.
     */
    @NonNull
    public static ExecutionCommand startSafImportCommand(@NonNull Context context,
                                                         int executionId,
                                                         @NonNull Uri archiveUri) throws Exception {
        if (isContainerMutationRunning()) {
            throw new IllegalStateException("Another container import or reset is already in progress.");
        }
        ensureInitialized(context);

        String displayName = queryDisplayName(context.getContentResolver(), archiveUri);
        final String safeName = sanitizeArchiveDisplayName(displayName);
        final int seq = IMPORT_SEQ.getAndIncrement();
        final String fifoName = "import-" + seq + ".fifo";
        final String doneName = fifoName + ".ok";
        final String stageName = allocateStagingDirName();
        final File hostTmpDir = getHostTmpDir(context);
        final File hostFifo = new File(hostTmpDir, fifoName);
        final File hostDone = new File(hostTmpDir, doneName);
        if (hostFifo.exists()) {
            //noinspection ResultOfMethodCallIgnored
            hostFifo.delete();
        }
        if (hostDone.exists()) {
            //noinspection ResultOfMethodCallIgnored
            hostDone.delete();
        }
        //noinspection OctalInteger
        Os.mkfifo(hostFifo.getAbsolutePath(), 0600);

        final Context appContext = context.getApplicationContext();
        Thread pumpThread = new Thread(() -> {
            byte[] buf = new byte[256 * 1024];
            try (InputStream in = appContext.getContentResolver().openInputStream(archiveUri);
                 FileOutputStream out = new FileOutputStream(hostFifo)) {
                if (in != null) {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                    out.flush();
                    // Write completion marker before closing FIFO write-end so reader observes it upon EOF
                    //noinspection ResultOfMethodCallIgnored
                    hostDone.createNewFile();
                }
            } catch (Exception e) {
                Logger.logWarn(LOG_TAG, "Archive stream closed: " + e.getMessage());
            } finally {
                //noinspection ResultOfMethodCallIgnored
                hostFifo.delete();
            }
        }, "vroot-saf-import-pump");
        pumpThread.setDaemon(true);
        pumpThread.start();

        File rescueDir = getRescueContainerDir(context);
        File rescueRootfs = getRescueRootfsDir(context);
        ensureContainerAuxDirs(rescueDir);

        File stageL2s = new File(getContainersBaseDir(context), stageName + "/.l2s");
        if (!stageL2s.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            stageL2s.mkdirs();
        }

        List<String> args = new ArrayList<>(42);
        args.add("--kill-on-exit");
        args.add("--strict-id0");
        args.add("-l");
        args.add("-r");
        args.add(rescueRootfs.getAbsolutePath());
        args.add("-w");
        args.add("/root");
        args.add("-b");
        args.add("/sys:/sys");
        args.add("-b");
        args.add(new File(rescueDir, "sysdata/sys_empty").getAbsolutePath() + ":/sys/fs/selinux");
        args.add("-b");
        args.add("/dev/urandom:/dev/random");
        args.add("-b");
        args.add(new File(rescueDir, "shm").getAbsolutePath() + ":/dev/shm");
        args.add("-b");
        args.add(getContainersBaseDir(context).getAbsolutePath() + ":/host-containers");
        args.add("-b");
        args.add(hostTmpDir.getAbsolutePath() + ":/host-tmp");
        args.add("--clean-env");
        args.add("-E");
        args.add("HOME=/root");
        args.add("-E");
        args.add("USER=root");
        args.add("-E");
        args.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        args.add("-E");
        args.add("LANG=C.UTF-8");
        args.add("-E");
        args.add("TZ=" + resolveHostTimezone());
        args.add("-E");
        args.add("PROOT_L2S_DIR=" + stageL2s.getAbsolutePath());
        args.add("-E");
        args.add("VROOT_STAGE_NAME=" + stageName);
        args.add("-E");
        args.add("VROOT_STREAM_DONE_FILE=/host-tmp/" + doneName);
        args.add("--");
        args.add("/bin/sh");
        args.add("-c");
        args.add("if /bin/vroot-ctl import-stream \"$1\" \"$2\"; then rm -f \"$3\"; exit 0; else "
            + "rm -f \"$3\"; echo ''; echo '[!] Import failed. Press Enter to close.'; read _r; exit 1; fi");
        args.add("sh");
        args.add(safeName);
        args.add("/host-tmp/" + fifoName);
        args.add("/host-tmp/" + doneName);

        return new ExecutionCommand(
            executionId,
            getVrootBinaryPath(context),
            args.toArray(new String[0]),
            null,
            context.getFilesDir().getAbsolutePath(),
            false,
            false
        );
    }

    @NonNull
    public static String sanitizeArchiveDisplayName(@Nullable String rawName) {
        if (rawName == null) {
            return "rootfs.tar.zst";
        }
        String trimmed = rawName.trim();
        if (trimmed.isEmpty()) {
            return "rootfs.tar.zst";
        }
        StringBuilder sb = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '/' || c == '\\' || c < 0x20 || c == 0x7f) {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    @Nullable
    private static String queryDisplayName(@NonNull ContentResolver resolver, @NonNull Uri uri) {
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        if (last != null) {
            int slash = last.lastIndexOf('/');
            return slash >= 0 ? last.substring(slash + 1) : last;
        }
        return null;
    }

    @Nullable
    private static String stripHostDirPrefix(@NonNull String path, @NonNull String dirPrefix, @NonNull String guestMount) {
        String cleanPrefix = dirPrefix;
        while (cleanPrefix.endsWith("/") && cleanPrefix.length() > 1) {
            cleanPrefix = cleanPrefix.substring(0, cleanPrefix.length() - 1);
        }
        if (path.equals(cleanPrefix)) {
            return guestMount;
        }
        if (path.startsWith(cleanPrefix + "/")) {
            String tail = path.substring(cleanPrefix.length());
            return "/".equals(guestMount) ? tail : (guestMount + tail);
        }
        return null;
    }

    @Nullable
    private static String mapCandidateToGuestPath(@NonNull File rootfsDir, @NonNull String candidate) {
        List<String> candidateForms = new ArrayList<>(2);
        candidateForms.add(candidate);
        try {
            String canon = new File(candidate).getCanonicalPath();
            if (!canon.equals(candidate)) {
                candidateForms.add(canon);
            }
        } catch (IOException ignored) {
        }

        List<String> rootfsPrefixes = new ArrayList<>(2);
        try {
            rootfsPrefixes.add(rootfsDir.getCanonicalPath());
        } catch (IOException ignored) {
        }
        String absRootfs = rootfsDir.getAbsolutePath();
        if (!rootfsPrefixes.contains(absRootfs)) {
            rootfsPrefixes.add(absRootfs);
        }

        for (String cForm : candidateForms) {
            for (String rPrefix : rootfsPrefixes) {
                String stripped = stripHostDirPrefix(cForm, rPrefix, "/");
                if (stripped != null) {
                    return stripped;
                }
            }
        }

        File containerDir = rootfsDir.getParentFile();
        if (containerDir != null) {
            File shmDir = new File(containerDir, "shm");
            List<String> shmPrefixes = new ArrayList<>(2);
            try {
                shmPrefixes.add(shmDir.getCanonicalPath());
            } catch (IOException ignored) {
            }
            String absShm = shmDir.getAbsolutePath();
            if (!shmPrefixes.contains(absShm)) {
                shmPrefixes.add(absShm);
            }
            for (String cForm : candidateForms) {
                for (String sPrefix : shmPrefixes) {
                    String stripped = stripHostDirPrefix(cForm, sPrefix, "/dev/shm");
                    if (stripped != null) {
                        return stripped;
                    }
                }
            }
        }

        return candidate;
    }

    @NonNull
    static String resolveGuestCwd(@NonNull File rootfsDir, @Nullable String candidate) {
        if (candidate == null || !candidate.startsWith("/")) {
            return "/root";
        }
        String guestPath = mapCandidateToGuestPath(rootfsDir, candidate);
        if (guestPath == null || !guestPath.startsWith("/") || guestPath.startsWith("/data/")) {
            return "/root";
        }
        if ("/".equals(guestPath)) {
            return rootfsDir.isDirectory() ? "/" : "/root";
        }
        if ("/dev/shm".equals(guestPath) || guestPath.startsWith("/dev/shm/")) {
            File containerDir = rootfsDir.getParentFile();
            if (containerDir != null) {
                String rel = guestPath.substring("/dev/shm".length());
                File shmTarget = rel.isEmpty()
                    ? new File(containerDir, "shm")
                    : new File(new File(containerDir, "shm"), rel.substring(1));
                if (shmTarget.isDirectory()) {
                    return guestPath;
                }
            }
        }
        File guestDir = new File(rootfsDir, guestPath.substring(1));
        if (guestDir.isDirectory()) {
            return guestPath;
        }
        return "/root";
    }

    @NonNull
    private static String resolveDebianShell(@NonNull File rootfsDir) {
        if (new File(rootfsDir, "bin/bash").exists() || new File(rootfsDir, "usr/bin/bash").exists()) {
            return "/bin/bash";
        }
        return "/bin/sh";
    }

    @NonNull
    private static String resolveDebianLocale(@NonNull File rootfsDir) {
        if (new File(rootfsDir, "usr/lib/locale/locale-archive").isFile()
            || new File(rootfsDir, "usr/lib/locale/en_US.utf8").isDirectory()
            || new File(rootfsDir, "usr/lib/locale/en_US.UTF-8").isDirectory()) {
            return "en_US.UTF-8";
        }
        return "C.UTF-8";
    }

    @NonNull
    private static String resolveHostTimezone() {
        String id = TimeZone.getDefault().getID();
        return (id != null && !id.isEmpty()) ? id : "UTC";
    }

    @NonNull
    public static String getDiagnosticsMarkdownString(@NonNull Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("## vroot Runtime\n\n");
        String vrootPath = getVrootBinaryPath(context);
        File vrootBin = new File(vrootPath);
        String selinux = com.termux.shared.android.SELinuxUtils.getContext();
        sb.append("- **Package**: `").append(context.getPackageName()).append("`\n");
        sb.append("- **Target SDK**: `").append(context.getApplicationInfo().targetSdkVersion).append("`\n");
        sb.append("- **SELinux Context**: `").append(selinux != null ? selinux : "unknown").append("`\n");
        sb.append("- **Runtime Binary**: `").append(vrootPath).append("` (")
            .append(vrootBin.isFile() ? vrootBin.length() + " bytes" : "missing").append(")\n");
        sb.append("- **Rescue Rootfs**: `").append(isRescueInstalled(context) ? "ready" : "not initialized").append("`\n");
        sb.append("- **Debian Rootfs**: `").append(isDebianInstalled(context)
            ? "installed (" + getDebianRootfsDir(context).getAbsolutePath() + ")"
            : "not installed").append("`\n");
        return sb.toString();
    }

    public static void deleteRecursively(@NonNull File target) {
        boolean isSymlink = false;
        try {
            // Check lstat first so symlinks are unlinked directly without descending into targets
            android.system.StructStat st = Os.lstat(target.getAbsolutePath());
            if (st == null) return;
            isSymlink = android.system.OsConstants.S_ISLNK(st.st_mode);
        } catch (RuntimeException stubOrError) {
            // Offline JVM unit-test fallback where android.jar Os.lstat throws Stub!
            if (!target.exists()) return;
            try {
                File parent = target.getParentFile();
                File canonParent = (parent != null) ? parent.getCanonicalFile() : null;
                File expectedCanon = (canonParent != null) ? new File(canonParent, target.getName()) : target;
                isSymlink = !expectedCanon.getCanonicalFile().equals(expectedCanon.getAbsoluteFile());
            } catch (IOException ignored) {
                isSymlink = false;
            }
        } catch (Exception e) {
            return;
        }
        if (!isSymlink && target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        target.delete();
    }
}
