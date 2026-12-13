package com.termux.filepicker;

import android.provider.DocumentsContract.Document;

import org.junit.Test;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

public class TermuxDocumentsProviderTest {

    private static File createTempDir(String prefix) throws IOException {
        return Files.createTempDirectory(prefix).toFile();
    }

    private static void writeText(File file, String text) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            assertTrue(parent.mkdirs());
        }
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void deleteTree(File target) throws IOException {
        if (Files.isSymbolicLink(target.toPath())) {
            Files.deleteIfExists(target.toPath());
            return;
        }
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteTree(child);
                }
            }
        }
        Files.deleteIfExists(target.toPath());
    }

    @Test
    public void testTreeConfinementBlocksTraversalSiblingPrefixAndSymlinkEscape() throws IOException {
        File root = createTempDir("vroot-doc-tree-");
        try {
            File baseDir = new File(root, "files");
            File grantedDir = new File(baseDir, "containers/debian/rootfs/root/work");
            File siblingPrefixDir = new File(baseDir, "containers/debian/rootfs/root/work-secret");
            File outsideSecret = new File(root, "shared_prefs/secret.xml");

            writeText(new File(grantedDir, "notes.txt"), "ok");
            writeText(new File(siblingPrefixDir, "token.txt"), "sibling");
            writeText(outsideSecret, "outside");

            File escapeLink = new File(grantedDir, "escape-link.xml");
            Files.createSymbolicLink(escapeLink.toPath(), outsideSecret.toPath());

            File internalTarget = new File(grantedDir, "sub/inner.txt");
            writeText(internalTarget, "inner");
            File internalLink = new File(grantedDir, "inner-link.txt");
            Files.createSymbolicLink(internalLink.toPath(), internalTarget.toPath());

            assertTrue(TermuxDocumentsProvider.isChildDocumentUnderBase(
                baseDir, grantedDir.getAbsolutePath(), new File(grantedDir, "notes.txt").getAbsolutePath()));
            assertTrue(TermuxDocumentsProvider.isChildDocumentUnderBase(
                baseDir, grantedDir.getAbsolutePath(), grantedDir.getAbsolutePath()));
            assertTrue(TermuxDocumentsProvider.isChildDocumentUnderBase(
                baseDir, grantedDir.getAbsolutePath(), internalLink.getAbsolutePath()));

            // Must reject ".." traversal out of granted subtree
            assertFalse(TermuxDocumentsProvider.isChildDocumentUnderBase(
                baseDir, grantedDir.getAbsolutePath(),
                new File(grantedDir, "../work-secret/token.txt").getAbsolutePath()));

            // Must reject sibling directory that shares raw string prefix ("work" vs "work-secret")
            assertFalse(TermuxDocumentsProvider.isChildDocumentUnderBase(
                baseDir, grantedDir.getAbsolutePath(),
                new File(siblingPrefixDir, "token.txt").getAbsolutePath()));

            // Must reject symlink inside granted subtree pointing outside baseDir
            assertFalse(TermuxDocumentsProvider.isChildDocumentUnderBase(
                baseDir, grantedDir.getAbsolutePath(), escapeLink.getAbsolutePath()));

            try {
                TermuxDocumentsProvider.resolveScopedFile(baseDir, outsideSecret.getAbsolutePath(), true);
                fail("Expected outside-base file access to fail");
            } catch (FileNotFoundException expected) {
                assertTrue(expected.getMessage().contains("outside"));
            }

            try {
                TermuxDocumentsProvider.resolveScopedFile(baseDir, escapeLink.getAbsolutePath(), true);
                fail("Expected escaping symlink access to fail");
            } catch (FileNotFoundException expected) {
                assertTrue(expected.getMessage().contains("outside"));
            }
        } finally {
            deleteTree(root);
        }
    }

    @Test
    public void testCreateScopedChildRejectsSeparatorsAndDotSegments() throws IOException {
        File baseDir = createTempDir("vroot-doc-create-");
        try {
            File sub = new File(baseDir, "sub");
            assertTrue(sub.mkdirs());

            for (String badName : new String[]{"../escape.txt", "nested/file.txt", "back\\slash.txt", ".", "..", "   "}) {
                try {
                    TermuxDocumentsProvider.createScopedChild(baseDir, sub.getAbsolutePath(), "text/plain", badName);
                    fail("Expected createScopedChild to reject display name: " + badName);
                } catch (FileNotFoundException expected) {
                    // expected
                }
            }

            File f1 = TermuxDocumentsProvider.createScopedChild(baseDir, sub.getAbsolutePath(), "text/plain", "report.txt");
            File f2 = TermuxDocumentsProvider.createScopedChild(baseDir, sub.getAbsolutePath(), "text/plain", "report.txt");
            File d1 = TermuxDocumentsProvider.createScopedChild(baseDir, sub.getAbsolutePath(), Document.MIME_TYPE_DIR, "folder");
            assertEquals("report.txt", f1.getName());
            assertEquals("report.txt (2)", f2.getName());
            assertTrue(d1.isDirectory());
        } finally {
            deleteTree(baseDir);
        }
    }

    @Test
    public void testSearchWorksThroughSymlinkedBaseDirCaseInsensitivelyAndSkipsCycles() throws IOException {
        File root = createTempDir("vroot-doc-search-");
        try {
            // Mirror Android /data/data/<pkg>/files -> /data/user/0/<pkg>/files canonical path split
            File realFilesDir = new File(root, "user_0/com.vroot.app/files");
            File legacyDataPkgDir = new File(root, "data/com.vroot.app");
            assertTrue(realFilesDir.mkdirs());
            assertTrue(legacyDataPkgDir.mkdirs());
            File symlinkBaseDir = new File(legacyDataPkgDir, "files");
            Files.createSymbolicLink(symlinkBaseDir.toPath(), realFilesDir.toPath());

            File etcDir = new File(symlinkBaseDir, "containers/debian/rootfs/etc");
            writeText(new File(etcDir, "Resolv.CONF"), "nameserver 1.1.1.1\n");
            writeText(new File(etcDir, "hosts"), "127.0.0.1 localhost\n");

            // Add host-dangling container symlink (/etc/mtab -> ../proc/self/mounts),
            // out-of-base symlink, and directory cycle symlink
            Files.createSymbolicLink(new File(etcDir, "mtab").toPath(), new File("../proc/self/mounts").toPath());
            File outsideFile = new File(root, "outside-resolv.conf");
            writeText(outsideFile, "secret\n");
            Files.createSymbolicLink(new File(etcDir, "ext-resolv.conf").toPath(), outsideFile.toPath());
            Files.createSymbolicLink(new File(etcDir, "loop").toPath(), etcDir.toPath());

            // Child listing skips dangling and escaping symlinks without throwing
            List<File> children = TermuxDocumentsProvider.collectScopedChildren(symlinkBaseDir, etcDir);
            Set<String> childNames = new HashSet<>();
            for (File c : children) {
                childNames.add(c.getName());
            }
            assertTrue(childNames.contains("Resolv.CONF"));
            assertTrue(childNames.contains("hosts"));
            assertFalse(childNames.contains("mtab"));
            assertFalse(childNames.contains("ext-resolv.conf"));

            // Non-directory listFiles() == null returns empty list instead of NPE
            assertTrue(TermuxDocumentsProvider.collectScopedChildren(symlinkBaseDir, new File(etcDir, "hosts")).isEmpty());

            // Search via symlinkBaseDir with uppercase query matches Resolv.CONF and ignores outside symlink + loop
            List<File> hits = TermuxDocumentsProvider.searchScopedFiles(symlinkBaseDir, symlinkBaseDir, "RESOLV", 50);
            assertEquals(1, hits.size());
            assertEquals("Resolv.CONF", hits.get(0).getName());
        } finally {
            deleteTree(root);
        }
    }
}
