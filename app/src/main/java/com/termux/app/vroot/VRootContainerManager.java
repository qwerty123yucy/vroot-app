package com.termux.app.vroot;

import android.content.ContentResolver;
import android.content.Context;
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

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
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

    private static final String LOG_TAG = "VRootContainerManager";
    private static final String RESCUE_ASSET_NAME = "rescue-rootfs.zip";
    private static final String RESCUE_STAMP_ASSET_NAME = "rescue-rootfs.sha256";
    private static final AtomicInteger IMPORT_SEQ = new AtomicInteger(1);

    private VRootContainerManager() {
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

    public static boolean isDebianInstalled(@NonNull Context context) {
        File rootfs = getDebianRootfsDir(context);
        if (!new File(rootfs, "usr").isDirectory() || !new File(rootfs, "etc").isDirectory()) {
            return false;
        }
        return new File(rootfs, "bin/bash").exists()
            || new File(rootfs, "usr/bin/bash").exists()
            || new File(rootfs, "bin/sh").exists()
            || new File(rootfs, "usr/bin/sh").exists();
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

    public static boolean isRescueInstalled(@NonNull Context context) {
        File rescueDir = getRescueContainerDir(context);
        File rootfs = getRescueRootfsDir(context);
        File stamp = new File(rescueDir, ".version");
        if (!stamp.isFile() || !new File(rootfs, "bin/busybox").canExecute()) {
            return false;
        }
        String expected = readExpectedRescueStamp(context);
        try (InputStream in = java.nio.file.Files.newInputStream(stamp.toPath())) {
            byte[] buf = new byte[128];
            int n = in.read(buf);
            if (n <= 0) return false;
            String ver = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
            return expected.equals(ver);
        } catch (Exception e) {
            return false;
        }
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
        ensureInitialized(context);

        String displayName = queryDisplayName(context.getContentResolver(), archiveUri);
        final String safeName = sanitizeArchiveDisplayName(displayName);
        final String fifoName = "import-" + IMPORT_SEQ.getAndIncrement() + ".fifo";
        final File hostFifo = new File(getHostTmpDir(context), fifoName);
        if (hostFifo.exists()) {
            //noinspection ResultOfMethodCallIgnored
            hostFifo.delete();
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

        File stageL2s = new File(getContainersBaseDir(context), ".staging-import/.l2s");
        if (!stageL2s.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            stageL2s.mkdirs();
        }

        List<String> args = new ArrayList<>(36);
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
        args.add(getHostTmpDir(context).getAbsolutePath() + ":/host-tmp");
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
        args.add("--");
        args.add("/bin/sh");
        args.add("-c");
        args.add("if /bin/vroot-ctl import-stream \"$1\" \"$2\"; then exit 0; else "
            + "echo ''; echo '[!] Import failed. Press Enter to close.'; read _r; exit 1; fi");
        args.add("sh");
        args.add(safeName);
        args.add("/host-tmp/" + fifoName);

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

    @NonNull
    private static String resolveGuestCwd(@NonNull File rootfsDir, @Nullable String candidate) {
        if (candidate != null && candidate.startsWith("/") && !candidate.startsWith("/data/")) {
            File guestDir = new File(rootfsDir, candidate.substring(1));
            if (guestDir.isDirectory()) {
                return candidate;
            }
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
        try {
            // Check lstat first so symlinks are unlinked directly without descending into targets
            if (Os.lstat(target.getAbsolutePath()) == null) return;
        } catch (Exception e) {
            return;
        }
        try {
            if (!android.system.OsConstants.S_ISLNK(Os.lstat(target.getAbsolutePath()).st_mode)
                && target.isDirectory()) {
                File[] children = target.listFiles();
                if (children != null) {
                    for (File child : children) {
                        deleteRecursively(child);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        //noinspection ResultOfMethodCallIgnored
        target.delete();
    }
}
