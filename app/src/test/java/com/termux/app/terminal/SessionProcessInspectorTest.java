package com.termux.app.terminal;

import com.termux.app.terminal.SessionProcessInspector.ProcReader;
import com.termux.app.terminal.SessionProcessInspector.ProcStat;
import com.termux.app.terminal.SessionProcessInspector.SessionDisplayModel;
import com.termux.app.terminal.SessionProcessInspector.SessionProcessInfo;
import com.termux.app.terminal.SessionProcessInspector.SessionTarget;

import org.junit.Assert;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

public class SessionProcessInspectorTest {

    private static final class FakeProc {
        final String stat;
        final byte[] cmdline;
        final String comm;
        final String cwd;
        final String exe;

        FakeProc(int pid, String comm, char state, int ppid, int pgrp, int tpgid, String cwd, String exe, String... argv) {
            this.stat = pid + " (" + comm + ") " + state + " " + ppid + " " + pgrp + " " + ppid + " 34816 " + tpgid + " 4194304";
            this.comm = comm;
            this.cwd = cwd;
            this.exe = exe;
            if (argv == null || argv.length == 0) {
                this.cmdline = new byte[0];
            } else {
                StringBuilder sb = new StringBuilder();
                for (String a : argv) {
                    sb.append(a).append('\0');
                }
                this.cmdline = sb.toString().getBytes(StandardCharsets.UTF_8);
            }
        }
    }

    private static final class FakeProcReader implements ProcReader {
        private final Map<Integer, FakeProc> procs = new HashMap<>();

        FakeProcReader add(int pid, String comm, char state, int ppid, int pgrp, int tpgid, String cwd, String... argv) {
            procs.put(pid, new FakeProc(pid, comm, state, ppid, pgrp, tpgid, cwd, null, argv));
            return this;
        }

        FakeProcReader addWithExe(int pid, String comm, char state, int ppid, int pgrp, int tpgid, String cwd, String exe, String... argv) {
            procs.put(pid, new FakeProc(pid, comm, state, ppid, pgrp, tpgid, cwd, exe, argv));
            return this;
        }

        @Override
        public String readStat(int pid) {
            FakeProc p = procs.get(pid);
            return p == null ? null : p.stat;
        }

        @Override
        public byte[] readCmdline(int pid) {
            FakeProc p = procs.get(pid);
            return p == null ? null : p.cmdline;
        }

        @Override
        public String readComm(int pid) {
            FakeProc p = procs.get(pid);
            return p == null ? null : p.comm;
        }

        @Override
        public String readCwd(int pid) {
            FakeProc p = procs.get(pid);
            return p == null ? null : p.cwd;
        }

        @Override
        public String readExe(int pid) {
            FakeProc p = procs.get(pid);
            return p == null ? null : p.exe;
        }

        @Override
        public int[] listPids() {
            int[] pids = new int[procs.size()];
            int i = 0;
            for (Integer pid : procs.keySet()) {
                pids[i++] = pid;
            }
            return pids;
        }
    }

    @Test
    public void testParseStatWithParensAndSpacesInComm() {
        ProcStat stat = SessionProcessInspector.parseStat(
            42, "42 (Web (Content) 1) S 10 42 10 34816 99 4194304 0 0"
        );
        Assert.assertNotNull(stat);
        Assert.assertEquals(42, stat.pid);
        Assert.assertEquals("Web (Content) 1", stat.comm);
        Assert.assertEquals('S', stat.state);
        Assert.assertEquals(10, stat.ppid);
        Assert.assertEquals(42, stat.pgrp);
        Assert.assertEquals(99, stat.tpgid);
    }

    @Test
    public void testNativeIdleShellAndCwdFormatting() {
        FakeProcReader reader = new FakeProcReader()
            .add(100, "bash", 'S', 1, 100, 100,
                "/data/data/com.vroot.app/files/home",
                "/data/data/com.vroot.app/files/usr/bin/bash", "-l")
            .add(200, "zsh", 'S', 1, 200, 200,
                "/data/data/com.vroot.app/files/home/projects/android/termux-app/app",
                "-zsh");

        SessionProcessInfo homeInfo = SessionProcessInspector.inspectSession(100, reader);
        Assert.assertNotNull(homeInfo);
        Assert.assertNull(homeInfo.prootLabel);
        Assert.assertEquals("bash", homeInfo.command);
        Assert.assertEquals("~", homeInfo.cwdDetail);
        Assert.assertTrue(homeInfo.isShellIdle);
        Assert.assertEquals("bash · ~", homeInfo.toDisplayString());

        SessionProcessInfo deepInfo = SessionProcessInspector.inspectSession(200, reader);
        Assert.assertNotNull(deepInfo);
        Assert.assertEquals("zsh", deepInfo.command);
        Assert.assertEquals("…/termux-app/app", deepInfo.cwdDetail);
        Assert.assertEquals("zsh · …/termux-app/app", deepInfo.toDisplayString());
    }

    @Test
    public void testNativeForegroundCommandWithArgsAndEnvWrapper() {
        FakeProcReader reader = new FakeProcReader()
            .add(100, "bash", 'S', 1, 100, 150, "/data/data/com.vroot.app/files/home", "/data/data/com.vroot.app/files/usr/bin/bash", "-l")
            .add(150, "python3", 'S', 100, 150, 150, "/data/data/com.vroot.app/files/home",
                "/usr/bin/env", "-i", "FOO=bar",
                "/data/data/com.vroot.app/files/usr/bin/python3",
                "/data/data/com.vroot.app/files/home/scripts/server.py", "--port", "8080");

        SessionProcessInfo info = SessionProcessInspector.inspectSession(100, reader);
        Assert.assertNotNull(info);
        Assert.assertNull(info.prootLabel);
        Assert.assertEquals("python3 ~/scripts/server.py --port 8080", info.command);
        Assert.assertNull(info.cwdDetail);
        Assert.assertFalse(info.isShellIdle);
    }

    @Test
    public void testProotDistroInnerShellAndAgy() {
        String[] realStyleProotArgs = new String[]{
            "/data/data/com.termux/files/usr/bin/proot",
            "--kill-on-exit",
            "--rootfs=.",
            "--cwd=/root",
            "--bind=/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/sysdata/stat:/proc/stat",
            "/bin/bash", "-c", "exec /bin/bash -i"
        };

        FakeProcReader reader = new FakeProcReader()
            // Session 1: proot debian running agy
            .add(11941, "bash", 'S', 10300, 11941, 12269, "/data/data/com.termux/files/home", "/data/data/com.termux/files/usr/bin/bash", "-l")
            .add(12012, "proot", 'S', 11941, 12012, 12269, "/data/data/com.termux/files/usr/var/lib/proot-distro/installed-rootfs/debian", realStyleProotArgs)
            .add(12019, "bash", 'S', 12012, 12019, 12269, "/", "/bin/bash", "-i")
            .add(12269, "agy", 'S', 12019, 12269, 12269, "/", "agy")
            // Session 2: proot debian idle at bash prompt
            .add(11974, "bash", 'S', 10300, 11974, 12090, "/data/data/com.termux/files/home", "/data/data/com.termux/files/usr/bin/bash", "-l")
            .add(12082, "proot", 'S', 11974, 12082, 12090, "/data/data/com.termux/files/usr/var/lib/proot-distro/installed-rootfs/debian", realStyleProotArgs)
            .add(12090, "bash", 'S', 12082, 12090, 12090, "/", "/bin/bash", "-i")
            // Session 3: proot debian running claude with args
            .add(13000, "bash", 'S', 10300, 13000, 13030, "/data/data/com.termux/files/home", "/data/data/com.termux/files/usr/bin/bash", "-l")
            .add(13010, "proot", 'S', 13000, 13010, 13030, "/", realStyleProotArgs)
            .add(13020, "bash", 'S', 13010, 13020, 13030, "/", "/bin/bash", "-i")
            .add(13030, "claude", 'S', 13020, 13030, 13030, "/", "/root/.local/bin/claude", "--resume", "/root/termux-app");

        Map<String, SessionProcessInfo> batch = SessionProcessInspector.inspectBatch(
            Arrays.asList(
                new SessionTarget("s1", 11941),
                new SessionTarget("s2", 11974),
                new SessionTarget("s3", 13000)
            ),
            reader
        );

        SessionProcessInfo s1 = batch.get("s1");
        Assert.assertNotNull(s1);
        Assert.assertEquals("debian", s1.prootLabel);
        Assert.assertEquals("agy", s1.command);
        Assert.assertNull(s1.cwdDetail);
        Assert.assertEquals("debian · agy", s1.toDisplayString());

        SessionProcessInfo s2 = batch.get("s2");
        Assert.assertNotNull(s2);
        Assert.assertEquals("debian", s2.prootLabel);
        Assert.assertEquals("bash", s2.command);
        Assert.assertNull("PRoot idle shell must not expose fake kernel root cwd", s2.cwdDetail);
        Assert.assertTrue(s2.isShellIdle);
        Assert.assertEquals("debian · bash", s2.toDisplayString());

        SessionProcessInfo s3 = batch.get("s3");
        Assert.assertNotNull(s3);
        Assert.assertEquals("debian", s3.prootLabel);
        Assert.assertEquals("claude --resume ~/termux-app", s3.command);
        Assert.assertEquals("debian · claude --resume ~/termux-app", s3.toDisplayString());
    }

    @Test
    public void testProotFallbackWhenTpgidPointsToProotItself() {
        FakeProcReader readerWithChild = new FakeProcReader()
            .add(100, "bash", 'S', 1, 100, 110, "/data/data/com.termux/files/home", "bash")
            .add(110, "proot", 'S', 100, 110, 110, "/", "/data/data/com.termux/files/usr/bin/proot", "-r", "/data/ubuntu-fs", "/bin/sh")
            .add(120, "python3", 'S', 110, 110, 110, "/", "/usr/bin/python3", "app.py");

        SessionProcessInfo penetrated = SessionProcessInspector.inspectSession(100, readerWithChild);
        Assert.assertNotNull(penetrated);
        Assert.assertEquals("ubuntu", penetrated.prootLabel);
        Assert.assertEquals("python3 app.py", penetrated.command);

        FakeProcReader readerStarting = new FakeProcReader()
            .add(100, "bash", 'S', 1, 100, 110, "/data/data/com.termux/files/home", "bash")
            .add(110, "proot", 'S', 100, 110, 110, "/", "/data/data/com.termux/files/usr/bin/proot", "--kill-on-exit", "--bind=/a:/b", "--rootfs=/data/alpine-rootfs");

        SessionProcessInfo starting = SessionProcessInspector.inspectSession(100, readerStarting);
        Assert.assertNotNull(starting);
        Assert.assertNull(starting.prootLabel);
        Assert.assertEquals("proot (alpine)", starting.command);
    }

    @Test
    public void testPipelineLeaderExitedFallsBackToActiveGroupMember() {
        FakeProcReader reader = new FakeProcReader()
            .add(100, "bash", 'S', 1, 100, 200, "/data/data/com.termux/files/home", "bash")
            .add(200, "cat", 'Z', 100, 200, 200, "/", "cat", "big.log")
            .add(201, "grep", 'S', 100, 200, 200, "/", "grep", "ERROR")
            .add(202, "less", 'S', 100, 200, 200, "/", "less", "-R");

        SessionProcessInfo info = SessionProcessInspector.inspectSession(100, reader);
        Assert.assertNotNull(info);
        Assert.assertEquals("less -R", info.command);
    }

    @Test
    public void testDirectProotSessionRootDetectedAsAncestor() {
        FakeProcReader reader = new FakeProcReader()
            .add(300, "proot", 'S', 1, 300, 310, "/", "/data/data/com.termux/files/usr/bin/proot", "-0", "/bin/sh")
            .add(310, "agy", 'S', 300, 310, 310, "/", "agy");

        SessionProcessInfo info = SessionProcessInspector.inspectSession(300, reader);
        Assert.assertNotNull(info);
        Assert.assertEquals("proot", info.prootLabel);
        Assert.assertEquals("agy", info.command);
        Assert.assertEquals("proot · agy", info.toDisplayString());
    }

    @Test
    public void testVrootDebianSessionAndStartupFallback() {
        String[] vrootArgs = new String[]{
            "/data/data/com.termux/files/usr/bin/vroot",
            "--kill-on-exit", "--strict-id0", "-l",
            "-r", "/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/rootfs",
            "-w", "/root",
            "--", "/bin/bash", "--noprofile", "--norc", "-c", "exec /bin/bash -i", "bash"
        };

        FakeProcReader reader = new FakeProcReader()
            .add(500, "bash", 'S', 1, 500, 530, "/data/data/com.termux/files/home", "/data/data/com.termux/files/usr/bin/bash", "-l")
            .add(510, "vroot", 'S', 500, 510, 530, "/data/data/com.termux/files/home", vrootArgs)
            .addWithExe(520, "bash", 'S', 510, 520, 530,
                "/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/rootfs/root",
                "/data/data/com.termux/files/usr/bin/vroot",
                "/bin/bash", "-i")
            .addWithExe(530, "agy", 'S', 520, 530, 530,
                "/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/rootfs/root/vroot",
                "/data/data/com.termux/files/usr/bin/vroot",
                "agy");

        SessionProcessInfo info = SessionProcessInspector.inspectSession(500, reader);
        Assert.assertNotNull(info);
        Assert.assertEquals("debian", info.prootLabel);
        Assert.assertEquals("agy", info.command);
        Assert.assertNull(info.cwdDetail);
        Assert.assertEquals("debian · agy", info.toDisplayString());

        FakeProcReader startingReader = new FakeProcReader()
            .add(600, "bash", 'S', 1, 600, 610, "/data/data/com.termux/files/home", "bash")
            .add(610, "vroot", 'S', 600, 610, 610, "/", "/data/data/com.termux/files/usr/bin/vroot", "--kill-on-exit", "-r", "/data/containers/arch/rootfs");

        SessionProcessInfo starting = SessionProcessInspector.inspectSession(600, startingReader);
        Assert.assertNotNull(starting);
        Assert.assertNull(starting.prootLabel);
        Assert.assertEquals("vroot (arch)", starting.command);

        // Direct vroot invocation without --kill-on-exit (no separate vroot supervisor parent; detected via /proc/<pid>/exe)
        FakeProcReader directVrootReader = new FakeProcReader()
            .add(700, "bash", 'S', 1, 700, 720, "/data/data/com.termux/files/home", "/data/data/com.termux/files/usr/bin/bash", "-l")
            .addWithExe(710, "bash", 'S', 700, 710, 720,
                "/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/rootfs/root",
                "/data/data/com.termux/files/usr/bin/vroot",
                "/bin/bash", "-i")
            .addWithExe(720, "agy", 'S', 710, 720, 720,
                "/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/rootfs/root",
                "/data/data/com.termux/files/usr/bin/vroot",
                "agy")
            .add(800, "bash", 'S', 1, 800, 810, "/data/data/com.termux/files/home", "bash")
            .addWithExe(810, "sh", 'S', 800, 810, 810, "/data/custom", "/data/data/com.termux/files/usr/bin/vroot", "/bin/sh");

        SessionProcessInfo directDebian = SessionProcessInspector.inspectSession(700, directVrootReader);
        Assert.assertNotNull(directDebian);
        Assert.assertEquals("debian · agy", directDebian.toDisplayString());

        SessionProcessInfo directGeneric = SessionProcessInspector.inspectSession(800, directVrootReader);
        Assert.assertNotNull(directGeneric);
        Assert.assertEquals("vroot · sh", directGeneric.toDisplayString());

        // Standalone vroot-app topology: session root PID is libvroot.so directly (no outer bash)
        String[] standaloneArgs = new String[]{
            "vroot", "--kill-on-exit", "--strict-id0", "-l",
            "-r", "/data/user/0/com.vroot.app/files/containers/debian/rootfs",
            "-w", "/root", "--", "/bin/bash", "-l"
        };
        FakeProcReader standaloneReader = new FakeProcReader()
            .addWithExe(900, "libvroot.so", 'S', 1, 900, 920,
                "/data/user/0/com.vroot.app/files",
                "/data/app/~~xyz/com.vroot.app-abc/lib/arm64/libvroot.so",
                standaloneArgs)
            .addWithExe(910, "bash", 'S', 900, 910, 920,
                "/data/user/0/com.vroot.app/files/containers/debian/rootfs/root",
                "/data/app/~~xyz/com.vroot.app-abc/lib/arm64/libvroot.so",
                "/bin/bash", "-l")
            .addWithExe(920, "agy", 'S', 910, 920, 920,
                "/data/user/0/com.vroot.app/files/containers/debian/rootfs/root/vroot",
                "/data/app/~~xyz/com.vroot.app-abc/lib/arm64/libvroot.so",
                "agy");

        SessionProcessInfo standaloneInfo = SessionProcessInspector.inspectSession(900, standaloneReader);
        Assert.assertNotNull(standaloneInfo);
        Assert.assertEquals("debian", standaloneInfo.prootLabel);
        Assert.assertEquals("agy", standaloneInfo.command);
        Assert.assertEquals("debian · agy", standaloneInfo.toDisplayString());
    }

    @Test
    public void testDisplayModelPrecedenceAndDeduplication() {
        SessionProcessInfo prootAgy = new SessionProcessInfo("debian", "agy", null, false);
        SessionProcessInfo nativeIdle = new SessionProcessInfo(null, "bash", "~/termux-app", true);

        // 1. No name, no OSC title -> single line with muted proot prefix
        SessionDisplayModel m1 = SessionProcessInspector.resolveDisplayModel(null, null, prootAgy, true, 0);
        Assert.assertEquals("debian · agy", m1.primaryText);
        Assert.assertEquals("debian · ".length(), m1.primaryMutedPrefixLength);
        Assert.assertEquals(0, m1.primaryMutedSuffixLength);
        Assert.assertFalse(m1.primaryBold);
        Assert.assertNull(m1.secondaryText);

        // 2. No name, app reported rich title -> reported title on primary, live command preserved on secondary
        SessionDisplayModel m2 = SessionProcessInspector.resolveDisplayModel(null, "Fix drawer list", prootAgy, true, 0);
        Assert.assertEquals("Fix drawer list", m2.primaryText);
        Assert.assertEquals("debian · agy", m2.secondaryText);

        // 3. No name, outer shell reported stale prompt title -> inner agy still visible on secondary!
        SessionDisplayModel m3 = SessionProcessInspector.resolveDisplayModel(null, "root@localhost: ~", prootAgy, true, 0);
        Assert.assertEquals("root@localhost: ~", m3.primaryText);
        Assert.assertEquals("debian · agy", m3.secondaryText);

        // 4. No name, outer layer reported just "debian" -> deduplicated into single "debian · agy"
        SessionDisplayModel m4 = SessionProcessInspector.resolveDisplayModel(null, "debian", prootAgy, true, 0);
        Assert.assertEquals("debian · agy", m4.primaryText);
        Assert.assertEquals("debian · ".length(), m4.primaryMutedPrefixLength);
        Assert.assertNull(m4.secondaryText);

        // 5. No name, app reported just "agy" -> deduplicated into single "debian · agy"
        SessionDisplayModel m5 = SessionProcessInspector.resolveDisplayModel(null, "agy", prootAgy, true, 0);
        Assert.assertEquals("debian · agy", m5.primaryText);
        Assert.assertNull(m5.secondaryText);

        // 6. Native idle shell with OSC title matching cwd -> single line without duplication
        SessionDisplayModel m6 = SessionProcessInspector.resolveDisplayModel(null, "~/termux-app", nativeIdle, true, 0);
        Assert.assertEquals("~/termux-app", m6.primaryText);
        Assert.assertNull(m6.secondaryText);

        // 7. Native idle shell without OSC title -> single line with muted cwd suffix
        SessionDisplayModel m7 = SessionProcessInspector.resolveDisplayModel(null, null, nativeIdle, true, 0);
        Assert.assertEquals("bash · ~/termux-app", m7.primaryText);
        Assert.assertEquals(0, m7.primaryMutedPrefixLength);
        Assert.assertEquals(" · ~/termux-app".length(), m7.primaryMutedSuffixLength);
        Assert.assertNull(m7.secondaryText);

        // 8. Manual name + no OSC title -> bold name + live command on secondary
        SessionDisplayModel m8 = SessionProcessInspector.resolveDisplayModel("Main", null, prootAgy, true, 0);
        Assert.assertEquals("Main", m8.primaryText);
        Assert.assertTrue(m8.primaryBold);
        Assert.assertEquals("debian · agy", m8.secondaryText);

        // 9. Manual name + OSC title "debian" + proot agy -> avoid "debian · debian · agy"
        SessionDisplayModel m9 = SessionProcessInspector.resolveDisplayModel("Main", "debian", prootAgy, true, 0);
        Assert.assertEquals("Main", m9.primaryText);
        Assert.assertEquals("debian · agy", m9.secondaryText);

        // 10. Manual name + distinct OSC title + live command -> reported title prioritized first, command kept
        SessionDisplayModel m10 = SessionProcessInspector.resolveDisplayModel("Main", "Fix drawer", prootAgy, true, 0);
        Assert.assertEquals("Main", m10.primaryText);
        Assert.assertEquals("Fix drawer · debian · agy", m10.secondaryText);

        // 11. Exited session with error code
        SessionDisplayModel m11 = SessionProcessInspector.resolveDisplayModel("Build", null, prootAgy, false, 1);
        Assert.assertEquals("Build", m11.primaryText);
        Assert.assertEquals("exited (1)", m11.secondaryText);
    }

    @Test
    public void testResolveSessionCwdDescendsPastVrootSubreaper() {
        String appFiles = "/data/user/0/com.vroot.app/files";
        String debianRootfs = appFiles + "/containers/debian/rootfs";

        // 1. --kill-on-exit outer subreaper (pid 500, tpgid=501) -> guest bash (pid 501) in /var/log
        FakeProcReader fgShellReader = new FakeProcReader()
            .add(500, "libvroot.so", 'S', 100, 500, 501, appFiles,
                "/data/app/com.vroot.app/lib/arm64/libvroot.so", "--kill-on-exit", "-r", debianRootfs, "--", "/bin/bash", "-l")
            .addWithExe(501, "bash", 'S', 500, 501, 501, debianRootfs + "/var/log",
                "/data/app/com.vroot.app/lib/arm64/libvroot.so", "/bin/bash", "-l");
        Assert.assertEquals(debianRootfs + "/var/log", SessionProcessInspector.resolveSessionCwd(500, fgShellReader));

        // 2. Non-job-control shell where tpgid stays on outer subreaper (pid 600, tpgid=600) -> child sh (pid 601)
        FakeProcReader subreaperTpgidReader = new FakeProcReader()
            .add(600, "libvroot.so", 'S', 100, 600, 600, appFiles,
                "/data/app/com.vroot.app/lib/arm64/libvroot.so", "--kill-on-exit", "-r", debianRootfs, "--", "/bin/sh", "-l")
            .addWithExe(601, "sh", 'S', 600, 600, 600, debianRootfs + "/root/workspace",
                "/data/app/com.vroot.app/lib/arm64/libvroot.so", "/bin/sh", "-l");
        Assert.assertEquals(debianRootfs + "/root/workspace",
            SessionProcessInspector.resolveSessionCwd(600, subreaperTpgidReader));
    }
}
