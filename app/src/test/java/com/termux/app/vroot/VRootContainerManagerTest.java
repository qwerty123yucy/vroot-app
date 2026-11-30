package com.termux.app.vroot;

import org.junit.Test;
import static org.junit.Assert.*;

public class VRootContainerManagerTest {

    @Test
    public void testSanitizeArchiveDisplayName() {
        assertEquals("debian-vroot.tar.zst", VRootContainerManager.sanitizeArchiveDisplayName("debian-vroot.tar.zst"));
        assertEquals("rootfs.tar.zst", VRootContainerManager.sanitizeArchiveDisplayName(null));
        assertEquals("rootfs.tar.zst", VRootContainerManager.sanitizeArchiveDisplayName("   "));
        assertEquals("dir_sub_file__name_.tar.gz",
            VRootContainerManager.sanitizeArchiveDisplayName("dir/sub\\file\r\nname\0.tar.gz"));
    }

    @Test
    public void testFormatProgressSummaryKnownTotal() {
        long total = 40L * 1024L * 1024L;
        assertEquals("0% (0.0 / 40.0 MiB)", VRootContainerManager.formatProgressSummary(0L, total));
        assertEquals("50% (20.0 / 40.0 MiB)", VRootContainerManager.formatProgressSummary(total / 2L, total));
        assertEquals("100% (40.0 / 40.0 MiB)", VRootContainerManager.formatProgressSummary(total, total));
        // Clamp above 100% cleanly
        assertEquals("100% (41.0 / 40.0 MiB)", VRootContainerManager.formatProgressSummary(total + 1024L * 1024L, total));
    }

    @Test
    public void testFormatProgressSummaryUnknownTotal() {
        assertEquals("12.5 MiB extracted", VRootContainerManager.formatProgressSummary((long) (12.5 * 1024 * 1024), -1L));
    }
}
