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
}
