package com.termux.shared.android;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * Standard procfs SELinux context reader without non-SDK reflection on {@code android.os.SELinux}.
 */
public class SELinuxUtils {

    @Nullable
    public static String getContext() {
        return readAttrFile("/proc/self/attr/current");
    }

    @Nullable
    public static String getPidContext(int pid) {
        if (pid <= 0) return null;
        return readAttrFile("/proc/" + pid + "/attr/current");
    }

    @Nullable
    public static String getFileContext(@NonNull String path) {
        return null;
    }

    @Nullable
    private static String readAttrFile(@NonNull String procPath) {
        File file = new File(procPath);
        if (!file.canRead()) return null;
        byte[] buf = new byte[256];
        try (FileInputStream in = new FileInputStream(file)) {
            int n = in.read(buf);
            if (n <= 0) return null;
            int len = n;
            while (len > 0 && (buf[len - 1] == 0 || buf[len - 1] == '\n' || buf[len - 1] == '\r')) {
                len--;
            }
            return len > 0 ? new String(buf, 0, len, StandardCharsets.UTF_8) : null;
        } catch (Exception ignored) {
            return null;
        }
    }
}
