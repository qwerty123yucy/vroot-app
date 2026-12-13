package com.termux.app.terminal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Inspects Linux {@code /proc} metadata for a Termux session to identify its active foreground
 * command (including processes running inside PRoot containers such as proot-distro).
 *
 * <p>All reads are passive and bounded; I/O should be invoked off the UI thread.
 */
public final class SessionProcessInspector {

    static final String TERMUX_HOME = TermuxConstants.TERMUX_HOME_DIR_PATH;
    static final String TERMUX_USR_BIN = TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH;
    static final String STORAGE_EMULATED_0 = "/storage/emulated/0";
    static final String PROOT_LABEL_FALLBACK = "proot";
    static final String VROOT_LABEL_FALLBACK = "vroot";

    private static final int MAX_STAT_BYTES = 4096;
    private static final int MAX_CMDLINE_BYTES = 16384;
    private static final int MAX_ANCESTOR_DEPTH = 12;
    private static final int MAX_COMMAND_CHARS = 120;
    private static final int MAX_CWD_CHARS = 24;

    private static final Set<String> SHELL_NAMES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "sh", "bash", "zsh", "fish", "dash", "ash", "mksh", "ksh", "tcsh", "csh",
        "nu", "elvish", "osh", "xonsh", "login"
    )));

    private static final Set<String> SHELL_IDLE_FLAGS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "-l", "-i", "-il", "-li", "--login", "--interactive"
    )));

    private SessionProcessInspector() {
    }

    /** Immutable snapshot of a session's active foreground command. */
    public static final class SessionProcessInfo {
        @Nullable
        public final String prootLabel;
        @NonNull
        public final String command;
        @Nullable
        public final String cwdDetail;
        public final boolean isShellIdle;

        public SessionProcessInfo(@Nullable String prootLabel, @NonNull String command,
                                  @Nullable String cwdDetail, boolean isShellIdle) {
            this.prootLabel = prootLabel;
            this.command = command;
            this.cwdDetail = cwdDetail;
            this.isShellIdle = isShellIdle;
        }

        /** Flat display string combining optional proot prefix, command, and optional cwd detail. */
        @NonNull
        public String toDisplayString() {
            StringBuilder sb = new StringBuilder();
            if (prootLabel != null && !prootLabel.isEmpty()) {
                sb.append(prootLabel).append(" · ");
            }
            sb.append(command);
            if (cwdDetail != null && !cwdDetail.isEmpty()) {
                sb.append(" · ").append(cwdDetail);
            }
            return sb.toString();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof SessionProcessInfo)) return false;
            SessionProcessInfo that = (SessionProcessInfo) o;
            return isShellIdle == that.isShellIdle
                && Objects.equals(prootLabel, that.prootLabel)
                && command.equals(that.command)
                && Objects.equals(cwdDetail, that.cwdDetail);
        }

        @Override
        public int hashCode() {
            return Objects.hash(prootLabel, command, cwdDetail, isShellIdle);
        }

        @NonNull
        @Override
        public String toString() {
            return toDisplayString();
        }
    }

    /** Lightweight input descriptor for batch inspection off the main thread. */
    public static final class SessionTarget {
        @NonNull
        public final String handle;
        public final int shellPid;

        public SessionTarget(@NonNull String handle, int shellPid) {
            this.handle = handle;
            this.shellPid = shellPid;
        }
    }

    /** Parsed subset of {@code /proc/<pid>/stat}. */
    static final class ProcStat {
        final int pid;
        @NonNull
        final String comm;
        final char state;
        final int ppid;
        final int pgrp;
        final int tpgid;

        ProcStat(int pid, @NonNull String comm, char state, int ppid, int pgrp, int tpgid) {
            this.pid = pid;
            this.comm = comm;
            this.state = state;
            this.ppid = ppid;
            this.pgrp = pgrp;
            this.tpgid = tpgid;
        }
    }

    /** Abstraction over {@code /proc} access for unit testing. */
    interface ProcReader {
        @Nullable
        String readStat(int pid);

        @Nullable
        byte[] readCmdline(int pid);

        @Nullable
        String readComm(int pid);

        @Nullable
        String readCwd(int pid);

        @Nullable
        String readExe(int pid);

        @NonNull
        int[] listPids();
    }

    private static final ProcReader SYSTEM_PROC_READER = new SystemProcReader();

    /**
     * Inspects a batch of sessions against {@code /proc}, sharing any fallback process scan
     * across all sessions in the batch.
     */
    @NonNull
    public static Map<String, SessionProcessInfo> inspectBatch(@NonNull List<SessionTarget> targets) {
        return inspectBatch(targets, SYSTEM_PROC_READER);
    }

    @NonNull
    static Map<String, SessionProcessInfo> inspectBatch(@NonNull List<SessionTarget> targets,
                                                        @NonNull ProcReader reader) {
        if (targets.isEmpty()) {
            return Collections.emptyMap();
        }
        ScanCache cache = new ScanCache(reader);
        Map<String, SessionProcessInfo> result = new HashMap<>(targets.size());
        for (SessionTarget target : targets) {
            if (target.shellPid <= 0) continue;
            SessionProcessInfo info = inspectSession(target.shellPid, cache);
            if (info != null) {
                result.put(target.handle, info);
            }
        }
        return result;
    }

    @Nullable
    public static SessionProcessInfo inspectSession(int shellPid) {
        if (shellPid <= 0) return null;
        return inspectSession(shellPid, new ScanCache(SYSTEM_PROC_READER));
    }

    @Nullable
    static SessionProcessInfo inspectSession(int shellPid, @NonNull ProcReader reader) {
        if (shellPid <= 0) return null;
        return inspectSession(shellPid, new ScanCache(reader));
    }

    /**
     * Resolves the kernel working directory of a session's active foreground or inner container
     * shell process, descending past outer {@code proot}/{@code vroot --kill-on-exit} supervisors.
     */
    @Nullable
    public static String resolveSessionCwd(int shellPid) {
        if (shellPid <= 0) return null;
        return resolveSessionCwd(shellPid, SYSTEM_PROC_READER);
    }

    @Nullable
    static String resolveSessionCwd(int shellPid, @NonNull ProcReader reader) {
        if (shellPid <= 0) return null;
        ScanCache cache = new ScanCache(reader);
        ProcStat shellStat = cache.getStat(shellPid);
        if (shellStat == null) {
            return cache.getCwd(shellPid);
        }

        int targetPid = resolveForegroundPid(shellPid, shellStat, cache);
        ProcStat targetStat = (targetPid == shellPid) ? shellStat : cache.getStat(targetPid);
        if (targetStat == null) {
            targetPid = shellPid;
            targetStat = shellStat;
        }

        for (int depth = 0; depth < 3; depth++) {
            List<String> args = cache.getArgs(targetPid);
            String comm = nonEmpty(cache.getComm(targetPid), targetStat.comm);
            if (!isProotProcess(comm, args)) {
                break;
            }
            int childPid = findBestChildOf(targetPid, cache);
            if (childPid <= 0) {
                break;
            }
            ProcStat childStat = cache.getStat(childPid);
            if (childStat == null) {
                break;
            }
            targetPid = childPid;
            targetStat = childStat;
        }

        String cwd = cache.getCwd(targetPid);
        if (cwd != null && !cwd.isEmpty()) {
            return cwd;
        }
        return (targetPid != shellPid) ? cache.getCwd(shellPid) : null;
    }

    @Nullable
    private static SessionProcessInfo inspectSession(int shellPid, @NonNull ScanCache cache) {
        ProcStat shellStat = cache.getStat(shellPid);
        if (shellStat == null) {
            return null;
        }

        int targetPid = resolveForegroundPid(shellPid, shellStat, cache);
        ProcStat targetStat = (targetPid == shellPid) ? shellStat : cache.getStat(targetPid);
        if (targetStat == null) {
            targetPid = shellPid;
            targetStat = shellStat;
        }

        List<String> targetArgs = cache.getArgs(targetPid);
        String targetComm = nonEmpty(cache.getComm(targetPid), targetStat.comm);

        // If the foreground process group is proot itself (e.g. during startup or non-job-control exec),
        // look for a live child process inside the container before falling back to a concise proot label.
        if (isProotProcess(targetComm, targetArgs)) {
            int childPid = findBestChildOf(targetPid, cache);
            if (childPid > 0) {
                ProcStat childStat = cache.getStat(childPid);
                if (childStat != null) {
                    targetPid = childPid;
                    targetStat = childStat;
                    targetArgs = cache.getArgs(targetPid);
                    targetComm = nonEmpty(cache.getComm(targetPid), targetStat.comm);
                }
            } else {
                String runtime = isVrootProcess(targetComm, targetArgs) ? VROOT_LABEL_FALLBACK : PROOT_LABEL_FALLBACK;
                String label = extractContainerLabel(targetArgs, cache.getCwd(targetPid), runtime);
                String display = runtime.equals(label) ? runtime : runtime + " (" + label + ")";
                return new SessionProcessInfo(null, display, null, false);
            }
        }

        String prootLabel = detectAncestorProotLabel(targetPid, shellPid, cache);
        if (prootLabel == null && isVrootExecutable(cache.getExe(targetPid))) {
            String distro = extractProotDistroName(cache.getCwd(targetPid));
            prootLabel = (distro != null) ? distro : VROOT_LABEL_FALLBACK;
        }
        boolean inProot = prootLabel != null;

        FormattedCommand formatted = formatCommand(targetArgs, targetComm, inProot);
        if (formatted == null) {
            return null;
        }

        // Only attach kernel /proc/<pid>/cwd for native Termux idle shells; PRoot maintains a
        // virtual user-space cwd while leaving the kernel cwd anchored at the rootfs root.
        String cwdDetail = null;
        if (formatted.isShellIdle && !inProot) {
            String rawCwd = cache.getCwd(targetPid);
            cwdDetail = formatDisplayCwd(rawCwd);
        }

        return new SessionProcessInfo(prootLabel, formatted.text, cwdDetail, formatted.isShellIdle);
    }

    private static int resolveForegroundPid(int shellPid, @NonNull ProcStat shellStat, @NonNull ScanCache cache) {
        int tpgid = shellStat.tpgid;
        if (tpgid <= 0 || tpgid == shellPid) {
            return shellPid;
        }

        ProcStat leaderStat = cache.getStat(tpgid);
        if (leaderStat != null && leaderStat.state != 'Z') {
            return tpgid;
        }

        // Pipeline leader may have already exited while downstream members of the same process group
        // are still running (e.g. "cat log | less").
        int bestPid = -1;
        boolean bestIsPreferred = false;
        for (ProcStat candidate : cache.getAllStats()) {
            if (candidate.pgrp != tpgid || candidate.state == 'Z') continue;
            List<String> args = cache.getArgs(candidate.pid);
            String comm = nonEmpty(cache.getComm(candidate.pid), candidate.comm);
            boolean preferred = !isProotProcess(comm, args) && !isShellName(stripLeadingDash(extractBasenameIfPath(comm)));
            if (bestPid < 0
                || (preferred && !bestIsPreferred)
                || (preferred == bestIsPreferred && candidate.pid > bestPid)) {
                bestPid = candidate.pid;
                bestIsPreferred = preferred;
            }
        }
        return bestPid > 0 ? bestPid : shellPid;
    }

    private static int findBestChildOf(int parentPid, @NonNull ScanCache cache) {
        int bestPid = -1;
        boolean bestIsNonShell = false;
        for (ProcStat candidate : cache.getAllStats()) {
            if (candidate.ppid != parentPid || candidate.state == 'Z') continue;
            String comm = nonEmpty(cache.getComm(candidate.pid), candidate.comm);
            boolean nonShell = !isShellName(stripLeadingDash(extractBasenameIfPath(comm)));
            if (bestPid < 0
                || (nonShell && !bestIsNonShell)
                || (nonShell == bestIsNonShell && candidate.pid > bestPid)) {
                bestPid = candidate.pid;
                bestIsNonShell = nonShell;
            }
        }
        return bestPid;
    }

    @Nullable
    private static String detectAncestorProotLabel(int startPid, int stopPid, @NonNull ScanCache cache) {
        int currentPid = startPid;
        Set<Integer> visited = new HashSet<>();
        for (int depth = 0; depth < MAX_ANCESTOR_DEPTH && currentPid > 1; depth++) {
            if (!visited.add(currentPid)) break;
            ProcStat stat = cache.getStat(currentPid);
            if (stat == null) break;
            int ppid = stat.ppid;
            if (ppid <= 1) break;

            ProcStat parentStat = cache.getStat(ppid);
            if (parentStat == null) break;
            List<String> parentArgs = cache.getArgs(ppid);
            String parentComm = nonEmpty(cache.getComm(ppid), parentStat.comm);
            if (isProotProcess(parentComm, parentArgs)) {
                String fallback = isVrootProcess(parentComm, parentArgs) ? VROOT_LABEL_FALLBACK : PROOT_LABEL_FALLBACK;
                return extractContainerLabel(parentArgs, cache.getCwd(ppid), fallback);
            }
            if (ppid == stopPid) break;
            currentPid = ppid;
        }
        return null;
    }

    static boolean isProotProcess(@Nullable String comm, @NonNull List<String> args) {
        if ("proot".equals(comm) || "vroot".equals(comm) || "libvroot.so".equals(comm)) return true;
        if (!args.isEmpty()) {
            String first = extractBasenameIfPath(stripLeadingDash(args.get(0)));
            return "proot".equals(first) || "vroot".equals(first) || "libvroot.so".equals(first);
        }
        return false;
    }

    private static boolean isVrootProcess(@Nullable String comm, @NonNull List<String> args) {
        if ("vroot".equals(comm) || "libvroot.so".equals(comm)) return true;
        if (!args.isEmpty()) {
            String first = extractBasenameIfPath(stripLeadingDash(args.get(0)));
            return "vroot".equals(first) || "libvroot.so".equals(first);
        }
        return false;
    }

    private static boolean isVrootExecutable(@Nullable String exePath) {
        if (exePath == null || exePath.isEmpty()) return false;
        String base = extractBasenameIfPath(exePath.trim());
        return "vroot".equals(base) || "libvroot.so".equals(base);
    }

    @NonNull
    static String extractProotLabel(@NonNull List<String> prootArgs, @Nullable String prootCwd) {
        return extractContainerLabel(prootArgs, prootCwd, PROOT_LABEL_FALLBACK);
    }

    @NonNull
    static String extractContainerLabel(@NonNull List<String> prootArgs, @Nullable String prootCwd,
                                        @NonNull String fallbackLabel) {
        // 1. Prefer explicit proot-distro container/rootfs path markers.
        for (String arg : prootArgs) {
            String distro = extractProotDistroName(arg);
            if (distro != null) return distro;
        }

        // 2. Fall back to explicit --rootfs / -r directory name (when not "." or "/").
        for (int i = 0; i < prootArgs.size(); i++) {
            String arg = prootArgs.get(i);
            String rootfs = null;
            if (arg.startsWith("--rootfs=")) {
                rootfs = arg.substring("--rootfs=".length());
            } else if (("--rootfs".equals(arg) || "-r".equals(arg)) && i + 1 < prootArgs.size()) {
                rootfs = prootArgs.get(i + 1);
            }
            if (rootfs != null) {
                String fromRootfs = normalizeDistroDirName(rootfs);
                if (fromRootfs != null) return fromRootfs;
            }
        }

        // 3. proot-distro often launches with "--rootfs=." after chdir into installed-rootfs/<distro>.
        if (prootCwd != null) {
            String distro = extractProotDistroName(prootCwd);
            if (distro != null) return distro;
        }

        return fallbackLabel;
    }

    @Nullable
    private static String extractProotDistroName(@Nullable String text) {
        if (text == null || text.isEmpty()) return null;
        String[] markers = {
            "proot-distro/installed-rootfs/",
            "proot-distro/containers/",
            "/files/containers/"
        };
        for (String marker : markers) {
            int idx = text.indexOf(marker);
            if (idx >= 0) {
                int start = idx + marker.length();
                int end = start;
                while (end < text.length()) {
                    char c = text.charAt(end);
                    if (c == '/' || c == ':' || Character.isWhitespace(c)) break;
                    end++;
                }
                String candidate = sanitizeProotLabel(text.substring(start, end));
                if (candidate != null) return candidate;
            }
        }
        return null;
    }

    @Nullable
    private static String normalizeDistroDirName(@NonNull String path) {
        String trimmed = path.trim();
        while (trimmed.endsWith("/") && trimmed.length() > 1) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isEmpty() || ".".equals(trimmed) || "..".equals(trimmed) || "/".equals(trimmed)) {
            return null;
        }
        String fromDistro = extractProotDistroName(trimmed);
        if (fromDistro != null) return fromDistro;

        int slash = trimmed.lastIndexOf('/');
        String base = (slash >= 0) ? trimmed.substring(slash + 1) : trimmed;
        if ("rootfs".equals(base) && slash > 0) {
            String parent = trimmed.substring(0, slash);
            int pSlash = parent.lastIndexOf('/');
            base = (pSlash >= 0) ? parent.substring(pSlash + 1) : parent;
        }
        if (base.endsWith("-rootfs") && base.length() > "-rootfs".length()) {
            base = base.substring(0, base.length() - "-rootfs".length());
        } else if (base.endsWith("-fs") && base.length() > "-fs".length()) {
            base = base.substring(0, base.length() - "-fs".length());
        }
        return sanitizeProotLabel(base);
    }

    @Nullable
    private static String sanitizeProotLabel(@Nullable String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 20) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '/' || c == ':' || Character.isWhitespace(c) || Character.isISOControl(c)) {
                return null;
            }
        }
        return s;
    }

    private static final class FormattedCommand {
        @NonNull
        final String text;
        final boolean isShellIdle;

        FormattedCommand(@NonNull String text, boolean isShellIdle) {
            this.text = text;
            this.isShellIdle = isShellIdle;
        }
    }

    @Nullable
    private static FormattedCommand formatCommand(@NonNull List<String> rawArgs, @Nullable String comm, boolean inProot) {
        List<String> args = new ArrayList<>();
        for (String a : rawArgs) {
            if (a != null && !a.isEmpty()) {
                args.add(a);
            }
        }

        if (args.isEmpty()) {
            String fallback = collapseWhitespace(comm);
            if (fallback.isEmpty()) return null;
            String clean = stripLeadingDash(extractBasenameIfPath(fallback));
            return new FormattedCommand(truncate(clean, MAX_COMMAND_CHARS), isShellName(clean));
        }

        int startIdx = skipEnvWrapper(args);
        String rawProgram = args.get(startIdx);
        String program;
        boolean looksLikeSetProcTitle = containsWhitespace(rawProgram);
        if (looksLikeSetProcTitle) {
            program = collapseWhitespace(rawProgram);
        } else {
            program = stripLeadingDash(extractBasenameIfPath(rawProgram));
            if (program.isEmpty() || "loader".equals(program)) {
                String fallback = collapseWhitespace(comm);
                if (!fallback.isEmpty()) {
                    program = stripLeadingDash(extractBasenameIfPath(fallback));
                }
            }
        }
        if (program.isEmpty()) return null;

        List<String> remaining = new ArrayList<>();
        for (int i = startIdx + 1; i < args.size(); i++) {
            String token = shortenArgToken(args.get(i), inProot);
            if (!token.isEmpty()) {
                remaining.add(token);
            }
        }

        // Collapse pure interactive/login shell invocations (e.g. "/bin/bash -i", "bash -l") to "bash".
        if (!looksLikeSetProcTitle && isShellName(program) && areOnlyIdleShellFlags(remaining)) {
            return new FormattedCommand(program, true);
        }

        StringBuilder sb = new StringBuilder(program);
        for (String token : remaining) {
            if (sb.length() >= MAX_COMMAND_CHARS) break;
            sb.append(' ').append(token);
        }
        return new FormattedCommand(truncate(sb.toString(), MAX_COMMAND_CHARS), false);
    }

    private static int skipEnvWrapper(@NonNull List<String> args) {
        if (args.isEmpty()) return 0;
        String first = extractBasenameIfPath(stripLeadingDash(args.get(0)));
        if (!"env".equals(first)) return 0;

        int i = 1;
        while (i < args.size()) {
            String a = args.get(i);
            if ("--".equals(a)) {
                i++;
                break;
            }
            if ("-u".equals(a) || "-C".equals(a) || "-S".equals(a) || "--unset".equals(a) || "--chdir".equals(a)) {
                i += 2;
                continue;
            }
            if (a.startsWith("-")) {
                i++;
                continue;
            }
            if (a.indexOf('=') > 0 && !a.startsWith("/")) {
                i++;
                continue;
            }
            break;
        }
        return i < args.size() ? i : 0;
    }

    private static boolean areOnlyIdleShellFlags(@NonNull List<String> remaining) {
        for (String token : remaining) {
            if (!SHELL_IDLE_FLAGS.contains(token)) {
                return false;
            }
        }
        return true;
    }

    @NonNull
    static String shortenArgToken(@NonNull String raw, boolean inProot) {
        String s = collapseWhitespace(raw);
        if (s.isEmpty()) return "";

        if (s.equals(TERMUX_HOME)) {
            return "~";
        }
        if (s.startsWith(TERMUX_HOME + "/")) {
            return "~" + s.substring(TERMUX_HOME.length());
        }
        if (s.startsWith(TERMUX_USR_BIN + "/") && !containsWhitespace(s)) {
            return s.substring(TERMUX_USR_BIN.length() + 1);
        }
        if (inProot) {
            if ("/root".equals(s)) return "~";
            if (s.startsWith("/root/")) return "~" + s.substring("/root".length());
        }
        if (s.equals(STORAGE_EMULATED_0)) {
            return "sdcard";
        }
        if (s.startsWith(STORAGE_EMULATED_0 + "/")) {
            return "sdcard" + s.substring(STORAGE_EMULATED_0.length());
        }
        return s;
    }

    @Nullable
    static String formatDisplayCwd(@Nullable String rawCwd) {
        if (rawCwd == null) return null;
        String path = rawCwd.trim();
        if (path.isEmpty()) return null;

        while (path.endsWith("/") && path.length() > 1) {
            path = path.substring(0, path.length() - 1);
        }

        if (path.equals(TERMUX_HOME)) {
            return "~";
        } else if (path.startsWith(TERMUX_HOME + "/")) {
            path = "~" + path.substring(TERMUX_HOME.length());
        } else if (path.equals(STORAGE_EMULATED_0)) {
            return "sdcard";
        } else if (path.startsWith(STORAGE_EMULATED_0 + "/")) {
            path = "sdcard" + path.substring(STORAGE_EMULATED_0.length());
        }

        if (path.length() <= MAX_CWD_CHARS) {
            return path;
        }

        int lastSlash = path.lastIndexOf('/');
        if (lastSlash <= 0 || lastSlash >= path.length() - 1) {
            return path;
        }
        String leaf = path.substring(lastSlash + 1);
        int prevSlash = path.lastIndexOf('/', lastSlash - 1);
        if (prevSlash >= 0) {
            String twoLevel = "…/" + path.substring(prevSlash + 1);
            if (twoLevel.length() <= MAX_CWD_CHARS) {
                return twoLevel;
            }
        }
        return "…/" + leaf;
    }

    /**
     * Normalizes an application-reported terminal title (OSC 0/2).
     * Returns {@code null} if blank so callers can fall back to process inspection.
     */
    @Nullable
    public static String normalizeReportedTitle(@Nullable String rawTitle) {
        if (rawTitle == null) return null;
        String collapsed = collapseWhitespace(rawTitle);
        return collapsed.isEmpty() ? null : collapsed;
    }

    /** Resolved two-line display model for a drawer session row. */
    public static final class SessionDisplayModel {
        @NonNull
        public final String primaryText;
        public final boolean primaryBold;
        public final int primaryMutedPrefixLength;
        public final int primaryMutedSuffixLength;
        @Nullable
        public final String secondaryText;

        SessionDisplayModel(@NonNull String primaryText, boolean primaryBold,
                            int primaryMutedPrefixLength, int primaryMutedSuffixLength,
                            @Nullable String secondaryText) {
            this.primaryText = primaryText;
            this.primaryBold = primaryBold;
            this.primaryMutedPrefixLength = primaryMutedPrefixLength;
            this.primaryMutedSuffixLength = primaryMutedSuffixLength;
            this.secondaryText = secondaryText;
        }
    }

    /**
     * Resolves what a session row should show given the user's manual session name, the
     * application-reported OSC title, and the live {@code /proc} foreground command.
     *
     * <p>Priority rules:
     * <ul>
     *   <li>Manual name (if set) always occupies the primary line; reported title and/or live
     *       command appear on the secondary line.</li>
     *   <li>Otherwise, an application-reported OSC title takes the primary line while the live
     *       command stays visible on the secondary line (so an outer/stale title never hides an
     *       inner process like {@code agy}), unless the two are redundant.</li>
     *   <li>When nothing is reported, the live command takes the primary line directly.</li>
     * </ul>
     */
    @NonNull
    public static SessionDisplayModel resolveDisplayModel(@Nullable String rawSessionName,
                                                          @Nullable String rawReportedTitle,
                                                          @Nullable SessionProcessInfo processInfo,
                                                          boolean isRunning,
                                                          int exitStatus) {
        String name = normalizeReportedTitle(rawSessionName);
        String title = normalizeReportedTitle(rawReportedTitle);
        SessionProcessInfo liveInfo = isRunning ? processInfo : null;
        String liveText = (liveInfo != null) ? liveInfo.toDisplayString() : null;

        if (name != null) {
            String secondary;
            if (title != null && !title.equalsIgnoreCase(name)) {
                if (liveInfo != null && !isTitleRedundantWithProcess(title, liveInfo)) {
                    secondary = title + " · " + liveText;
                } else if (liveText != null && isTitleSubsetOfProcess(title, liveInfo)) {
                    secondary = liveText;
                } else {
                    secondary = title;
                }
            } else if (liveText != null) {
                secondary = liveText;
            } else if (!isRunning) {
                secondary = formatExitStatus(exitStatus);
            } else {
                secondary = null;
            }
            return new SessionDisplayModel(name, true, 0, 0, secondary);
        }

        if (title != null) {
            if (liveInfo != null && isTitleSubsetOfProcess(title, liveInfo)) {
                // e.g. OSC title is just "debian" or "agy" while live command is "debian · agy":
                // collapse cleanly into a single structured line with no duplication.
                return fromProcessInfo(liveInfo, null);
            }
            String secondary = null;
            if (liveInfo != null && !isTitleRedundantWithProcess(title, liveInfo)) {
                secondary = liveText;
            } else if (!isRunning) {
                secondary = formatExitStatus(exitStatus);
            }
            return new SessionDisplayModel(title, false, 0, 0, secondary);
        }

        if (liveInfo != null) {
            return fromProcessInfo(liveInfo, null);
        }

        if (!isRunning) {
            return new SessionDisplayModel(formatExitStatus(exitStatus), false, 0, 0, null);
        }

        return new SessionDisplayModel("", false, 0, 0, null);
    }

    @NonNull
    private static SessionDisplayModel fromProcessInfo(@NonNull SessionProcessInfo info,
                                                       @Nullable String secondary) {
        StringBuilder sb = new StringBuilder();
        int mutedPrefix = 0;
        if (info.prootLabel != null && !info.prootLabel.isEmpty()) {
            sb.append(info.prootLabel).append(" · ");
            mutedPrefix = sb.length();
        }
        sb.append(info.command);
        int mutedSuffix = 0;
        if (info.cwdDetail != null && !info.cwdDetail.isEmpty()) {
            int beforeSuffix = sb.length();
            sb.append(" · ").append(info.cwdDetail);
            mutedSuffix = sb.length() - beforeSuffix;
        }
        return new SessionDisplayModel(sb.toString(), false, mutedPrefix, mutedSuffix, secondary);
    }

    private static boolean isTitleSubsetOfProcess(@NonNull String title, @NonNull SessionProcessInfo info) {
        if (title.equalsIgnoreCase(info.toDisplayString())) return true;
        if (title.equalsIgnoreCase(info.command)) return true;
        if (info.prootLabel != null && title.equalsIgnoreCase(info.prootLabel)) return true;
        return false;
    }

    private static boolean isTitleRedundantWithProcess(@NonNull String title, @NonNull SessionProcessInfo info) {
        if (isTitleSubsetOfProcess(title, info)) return true;
        if (info.cwdDetail != null && title.equalsIgnoreCase(info.cwdDetail)) return true;
        return false;
    }

    @NonNull
    private static String formatExitStatus(int exitStatus) {
        if (exitStatus == 0) return "exited";
        if (exitStatus < 0) return "signal " + (-exitStatus);
        return "exited (" + exitStatus + ")";
    }

    @Nullable
    static ProcStat parseStat(int expectedPid, @Nullable String rawStat) {
        if (rawStat == null || rawStat.isEmpty()) return null;
        int lparen = rawStat.indexOf('(');
        int rparen = rawStat.lastIndexOf(')');
        if (lparen < 0 || rparen <= lparen || rparen + 2 >= rawStat.length()) {
            return null;
        }

        String comm = rawStat.substring(lparen + 1, rparen);
        String rest = rawStat.substring(rparen + 2).trim();
        String[] fields = rest.split("\\s+");
        // state(0) ppid(1) pgrp(2) session(3) tty_nr(4) tpgid(5)
        if (fields.length < 6 || fields[0].isEmpty()) {
            return null;
        }
        try {
            char state = fields[0].charAt(0);
            int ppid = Integer.parseInt(fields[1]);
            int pgrp = Integer.parseInt(fields[2]);
            int tpgid = Integer.parseInt(fields[5]);
            return new ProcStat(expectedPid, comm, state, ppid, pgrp, tpgid);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @NonNull
    static List<String> parseCmdline(@Nullable byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            return Collections.emptyList();
        }
        List<String> args = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < rawBytes.length; i++) {
            if (rawBytes[i] == 0) {
                if (i > start) {
                    args.add(new String(rawBytes, start, i - start, StandardCharsets.UTF_8));
                }
                start = i + 1;
            }
        }
        if (start < rawBytes.length) {
            args.add(new String(rawBytes, start, rawBytes.length - start, StandardCharsets.UTF_8));
        }
        return args;
    }

    private static boolean isShellName(@Nullable String name) {
        return name != null && SHELL_NAMES.contains(name);
    }

    @NonNull
    private static String stripLeadingDash(@NonNull String name) {
        if (name.length() > 1 && name.charAt(0) == '-' && !containsWhitespace(name)) {
            return name.substring(1);
        }
        return name;
    }

    @NonNull
    private static String extractBasenameIfPath(@NonNull String token) {
        int slash = token.lastIndexOf('/');
        if (slash >= 0 && slash < token.length() - 1) {
            return token.substring(slash + 1);
        }
        return token;
    }

    private static boolean containsWhitespace(@NonNull String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return true;
        }
        return false;
    }

    @NonNull
    private static String collapseWhitespace(@Nullable String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        boolean lastWasSpace = true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                if (!lastWasSpace) {
                    sb.append(' ');
                    lastWasSpace = true;
                }
            } else {
                sb.append(c);
                lastWasSpace = false;
            }
        }
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == ' ') {
            sb.setLength(len - 1);
        }
        return sb.toString();
    }

    @NonNull
    private static String truncate(@NonNull String s, int maxChars) {
        if (s.length() <= maxChars) return s;
        return s.substring(0, maxChars).trim();
    }

    @Nullable
    private static String nonEmpty(@Nullable String first, @Nullable String second) {
        if (first != null && !first.isEmpty()) return first;
        if (second != null && !second.isEmpty()) return second;
        return null;
    }

    /** Per-batch cache so direct reads and lazy /proc scans are never duplicated. */
    private static final class ScanCache {
        private final ProcReader mReader;
        private final Map<Integer, ProcStat> mStats = new HashMap<>();
        private final Map<Integer, List<String>> mArgs = new HashMap<>();
        private final Map<Integer, String> mComms = new HashMap<>();
        private final Map<Integer, String> mCwds = new HashMap<>();
        private final Map<Integer, String> mExes = new HashMap<>();
        private List<ProcStat> mAllStats;

        ScanCache(@NonNull ProcReader reader) {
            mReader = reader;
        }

        @Nullable
        ProcStat getStat(int pid) {
            if (mStats.containsKey(pid)) {
                return mStats.get(pid);
            }
            ProcStat stat = parseStat(pid, mReader.readStat(pid));
            mStats.put(pid, stat);
            return stat;
        }

        @NonNull
        List<String> getArgs(int pid) {
            List<String> cached = mArgs.get(pid);
            if (cached != null) return cached;
            List<String> parsed = parseCmdline(mReader.readCmdline(pid));
            mArgs.put(pid, parsed);
            return parsed;
        }

        @Nullable
        String getComm(int pid) {
            if (mComms.containsKey(pid)) {
                return mComms.get(pid);
            }
            String comm = mReader.readComm(pid);
            if (comm != null) comm = comm.trim();
            mComms.put(pid, comm);
            return comm;
        }

        @Nullable
        String getCwd(int pid) {
            if (mCwds.containsKey(pid)) {
                return mCwds.get(pid);
            }
            String cwd = mReader.readCwd(pid);
            mCwds.put(pid, cwd);
            return cwd;
        }

        @Nullable
        String getExe(int pid) {
            if (mExes.containsKey(pid)) {
                return mExes.get(pid);
            }
            String exe = mReader.readExe(pid);
            mExes.put(pid, exe);
            return exe;
        }

        @NonNull
        List<ProcStat> getAllStats() {
            if (mAllStats != null) return mAllStats;
            int[] pids = mReader.listPids();
            List<ProcStat> list = new ArrayList<>(pids.length);
            for (int pid : pids) {
                ProcStat stat = getStat(pid);
                if (stat != null) {
                    list.add(stat);
                }
            }
            mAllStats = list;
            return list;
        }
    }

    private static final class SystemProcReader implements ProcReader {

        @Nullable
        @Override
        public String readStat(int pid) {
            byte[] bytes = readFileBounded("/proc/" + pid + "/stat", MAX_STAT_BYTES);
            return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        }

        @Nullable
        @Override
        public byte[] readCmdline(int pid) {
            return readFileBounded("/proc/" + pid + "/cmdline", MAX_CMDLINE_BYTES);
        }

        @Nullable
        @Override
        public String readComm(int pid) {
            byte[] bytes = readFileBounded("/proc/" + pid + "/comm", 256);
            return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        }

        @Nullable
        @Override
        public String readCwd(int pid) {
            String path = "/proc/" + pid + "/cwd";
            try {
                String target = android.system.Os.readlink(path);
                if (target != null && !target.isEmpty() && !path.equals(target)) {
                    if (target.endsWith(" (deleted)")) {
                        target = target.substring(0, target.length() - " (deleted)".length());
                    }
                    return target.isEmpty() ? null : target;
                }
            } catch (Throwable ignored) {
                // Fall back to File.getCanonicalPath() when Os.readlink is unavailable (e.g. host JVM).
            }
            try {
                String symlink = path + "/";
                String canonical = new File(symlink).getCanonicalPath();
                String withSlash = canonical.endsWith("/") ? canonical : canonical + "/";
                if (!symlink.equals(withSlash)) {
                    return canonical;
                }
            } catch (IOException | SecurityException ignored) {
                // Process may have exited or cwd may be inaccessible.
            }
            return null;
        }

        @Nullable
        @Override
        public String readExe(int pid) {
            String path = "/proc/" + pid + "/exe";
            try {
                String target = android.system.Os.readlink(path);
                if (target != null && !target.isEmpty() && !path.equals(target)) {
                    if (target.endsWith(" (deleted)")) {
                        target = target.substring(0, target.length() - " (deleted)".length());
                    }
                    return target.isEmpty() ? null : target;
                }
            } catch (Throwable ignored) {
                // Process may have exited or exe symlink may be inaccessible.
            }
            return null;
        }

        @NonNull
        @Override
        public int[] listPids() {
            String[] names = new File("/proc").list();
            if (names == null || names.length == 0) {
                return new int[0];
            }
            int[] buffer = new int[names.length];
            int count = 0;
            for (String name : names) {
                int pid = parsePositivePid(name);
                if (pid > 0) {
                    buffer[count++] = pid;
                }
            }
            return count == buffer.length ? buffer : Arrays.copyOf(buffer, count);
        }

        private static int parsePositivePid(@NonNull String name) {
            int len = name.length();
            if (len == 0 || len > 9) return -1;
            int value = 0;
            for (int i = 0; i < len; i++) {
                char c = name.charAt(i);
                if (c < '0' || c > '9') return -1;
                value = value * 10 + (c - '0');
            }
            return value > 0 ? value : -1;
        }

        @Nullable
        private static byte[] readFileBounded(@NonNull String path, int maxBytes) {
            try (FileInputStream in = new FileInputStream(path)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(512, maxBytes));
                byte[] buf = new byte[Math.min(2048, maxBytes)];
                int total = 0;
                int read;
                while (total < maxBytes && (read = in.read(buf, 0, Math.min(buf.length, maxBytes - total))) > 0) {
                    out.write(buf, 0, read);
                    total += read;
                }
                return out.toByteArray();
            } catch (IOException | SecurityException ignored) {
                return null;
            }
        }
    }
}
