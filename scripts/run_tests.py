#!/usr/bin/env python3
"""Offline unit test runner for all 4 vroot-app modules (terminal-emulator, CustomGlyphRenderer,
FloatingOverlayEngine, and SessionProcessInspector)."""
import glob
import os
import shutil
import subprocess

TOOLS = os.environ.get("VROOT_BUILD_TOOLS", "/opt/termux-build-tools")
ANDROID_JAR = os.environ.get(
    "VROOT_ANDROID_JAR",
    f"{TOOLS}/android-36.jar" if os.path.isfile(f"{TOOLS}/android-36.jar") else f"{TOOLS}/android.jar",
)
REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CACHE = f"{REPO}/build/.tool-cache"
WORK = "/tmp/vroot-app-unit-tests"


def main():
    shutil.rmtree(WORK, ignore_errors=True)
    os.makedirs(f"{WORK}/stubs/junit/framework", exist_ok=True)
    os.makedirs(f"{WORK}/stubs/org/junit", exist_ok=True)
    os.makedirs(f"{WORK}/classes", exist_ok=True)

    try:
        with open(f"{WORK}/stubs/junit/framework/AssertionFailedError.java", "w") as f:
            f.write(
                "package junit.framework;\n"
                "public class AssertionFailedError extends AssertionError {\n"
                "    public AssertionFailedError() { super(); }\n"
                "    public AssertionFailedError(String msg) { super(msg); }\n"
                "}\n"
            )

        with open(f"{WORK}/stubs/org/junit/Test.java", "w") as f:
            f.write(
                "package org.junit;\n"
                "import java.lang.annotation.*;\n"
                "@Retention(RetentionPolicy.RUNTIME)\n"
                "@Target(ElementType.METHOD)\n"
                "public @interface Test {}\n"
            )

        with open(f"{WORK}/stubs/junit/framework/TestCase.java", "w") as f:
            f.write(
                "package junit.framework;\n"
                "import java.util.Objects;\n"
                "public abstract class TestCase {\n"
                "    protected void setUp() throws Exception {}\n"
                "    protected void tearDown() throws Exception {}\n"
                "    public static void assertTrue(boolean c) { if (!c) throw new AssertionFailedError(\"Expected true\"); }\n"
                "    public static void assertTrue(String m, boolean c) { if (!c) throw new AssertionFailedError(m); }\n"
                "    public static void assertFalse(boolean c) { if (c) throw new AssertionFailedError(\"Expected false\"); }\n"
                "    public static void assertFalse(String m, boolean c) { if (c) throw new AssertionFailedError(m); }\n"
                "    public static void assertNull(Object o) { if (o != null) throw new AssertionFailedError(\"Expected null, got \" + o); }\n"
                "    public static void assertNull(String m, Object o) { if (o != null) throw new AssertionFailedError(m + \": Expected null, got \" + o); }\n"
                "    public static void assertNotNull(Object o) { if (o == null) throw new AssertionFailedError(\"Expected non-null\"); }\n"
                "    public static void assertNotNull(String m, Object o) { if (o == null) throw new AssertionFailedError(m); }\n"
                "    public static void assertEquals(Object a, Object b) { if (!Objects.equals(a, b)) throw new AssertionFailedError(\"Expected <\" + a + \"> but got <\" + b + \">\"); }\n"
                "    public static void assertEquals(String m, Object a, Object b) { if (!Objects.equals(a, b)) throw new AssertionFailedError(m + \": Expected <\" + a + \"> but got <\" + b + \">\"); }\n"
                "    public static void assertEquals(long a, long b) { if (a != b) throw new AssertionFailedError(\"Expected \" + a + \" but got \" + b); }\n"
                "    public static void assertEquals(String m, long a, long b) { if (a != b) throw new AssertionFailedError(m + \": Expected \" + a + \" but got \" + b); }\n"
                "    public static void assertEquals(double a, double b, double d) { if (Math.abs(a - b) > d) throw new AssertionFailedError(\"Expected \" + a + \" but got \" + b); }\n"
                "    public static void assertEquals(String m, double a, double b, double d) { if (Math.abs(a - b) > d) throw new AssertionFailedError(m + \": Expected \" + a + \" but got \" + b); }\n"
                "    public static void assertNotEquals(long a, long b) { if (a == b) throw new AssertionFailedError(\"Expected != \" + a); }\n"
                "    public static void assertNotEquals(Object a, Object b) { if (Objects.equals(a, b)) throw new AssertionFailedError(\"Expected != \" + a); }\n"
                "    public static void fail(String m) { throw new AssertionFailedError(m); }\n"
                "    public static void fail() { throw new AssertionFailedError(\"Failed\"); }\n"
                "}\n"
            )

        with open(f"{WORK}/stubs/org/junit/Assert.java", "w") as f:
            f.write("package org.junit;\npublic class Assert extends junit.framework.TestCase {}\n")

        with open(f"{WORK}/stubs/TestRunner.java", "w") as f:
            f.write(
                "import java.lang.reflect.Method;\n"
                "import junit.framework.TestCase;\n"
                "import org.junit.Test;\n"
                "public class TestRunner {\n"
                "    public static void main(String[] args) throws Exception {\n"
                "        int passed = 0;\n"
                "        Method setUp = TestCase.class.getDeclaredMethod(\"setUp\");\n"
                "        setUp.setAccessible(true);\n"
                "        Method tearDown = TestCase.class.getDeclaredMethod(\"tearDown\");\n"
                "        tearDown.setAccessible(true);\n"
                "        for (String clsName : args) {\n"
                "            Class<?> cls = Class.forName(clsName);\n"
                "            for (Method m : cls.getMethods()) {\n"
                "                boolean isTest = (TestCase.class.isAssignableFrom(cls) && m.getName().startsWith(\"test\") && m.getParameterCount() == 0)\n"
                "                    || (m.isAnnotationPresent(Test.class) && m.getParameterCount() == 0);\n"
                "                if (!isTest) continue;\n"
                "                Object inst = cls.getDeclaredConstructor().newInstance();\n"
                "                if (inst instanceof TestCase) setUp.invoke(inst);\n"
                "                try {\n"
                "                    m.invoke(inst);\n"
                "                    passed++;\n"
                "                } finally {\n"
                "                    if (inst instanceof TestCase) tearDown.invoke(inst);\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "        System.out.println(\"ALL VROOT-APP UNIT TESTS PASSED: \" + passed);\n"
                "    }\n"
                "}\n"
            )

        srcs = glob.glob(f"{WORK}/stubs/**/*.java", recursive=True)
        srcs += glob.glob(f"{CACHE}/gen/**/*.java", recursive=True)
        srcs += glob.glob(f"{CACHE}/ann-stubs/**/*.java", recursive=True)
        for mod in ("terminal-emulator", "terminal-view", "termux-shared", "app"):
            srcs += glob.glob(f"{REPO}/{mod}/src/main/java/**/*.java", recursive=True)
        srcs += glob.glob(f"{REPO}/terminal-emulator/src/test/java/**/*.java", recursive=True)
        srcs += [
            f"{REPO}/terminal-view/src/test/java/com/termux/view/CustomGlyphRendererTest.java",
            f"{REPO}/terminal-view/src/test/java/com/termux/view/GlyphWidthCacheTest.java",
            f"{REPO}/app/src/test/java/com/termux/app/overlay/FloatingOverlayEngineTest.java",
            f"{REPO}/app/src/test/java/com/termux/app/terminal/SessionProcessInspectorTest.java",
            f"{REPO}/app/src/test/java/com/termux/app/vroot/VRootContainerManagerTest.java",
        ]

        cp = f"{ANDROID_JAR}:{TOOLS}/annotation-1.3.0.jar:{CACHE}/drawerlayout-classes.jar:{CACHE}/filtered-base-classes.jar"
        subprocess.run(
            [
                "java", "-jar", "/usr/share/java/eclipse-jdt-core-compiler-batch.jar",
                "-1.8", "-encoding", "UTF-8", "-nowarn",
                "-classpath", cp,
                "-d", f"{WORK}/classes",
            ] + sorted(srcs),
            check=True,
        )

        test_classes = [
            f"com.termux.terminal.{os.path.basename(p)[:-5]}"
            for p in sorted(glob.glob(f"{REPO}/terminal-emulator/src/test/java/**/*Test.java", recursive=True))
        ] + [
            "com.termux.view.CustomGlyphRendererTest",
            "com.termux.view.GlyphWidthCacheTest",
            "com.termux.app.overlay.FloatingOverlayEngineTest",
            "com.termux.app.terminal.SessionProcessInspectorTest",
            "com.termux.app.vroot.VRootContainerManagerTest",
        ]

        subprocess.run(
            ["java", "-cp", f"{WORK}/classes:{cp}", "TestRunner"] + test_classes,
            check=True,
        )
        vroot_ctl_test = os.path.join(REPO, "scripts", "test_vroot_ctl.py")
        if os.path.isfile(vroot_ctl_test):
            subprocess.run(["python3", vroot_ctl_test], check=True)
    finally:
        shutil.rmtree(WORK, ignore_errors=True)


if __name__ == "__main__":
    main()
