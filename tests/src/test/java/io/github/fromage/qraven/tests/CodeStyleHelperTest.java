package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.BuildFileGenerator;
import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.runtime.CodeStyleHelper;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CodeStyleHelperTest {

    static CodeStyleHelper helper;

    @BeforeAll
    static void init() {
        helper = new CodeStyleHelper(Path.of("."), null, null);
    }

    @AfterAll
    static void cleanup() {
        if (helper != null) {
            helper.close();
        }
    }

    private Path writeJavaFile(Path dir, String content) throws IOException {
        Path file = dir.resolve("Test.java");
        Files.writeString(file, content);
        return file;
    }

    @Test
    void sortImports_groupsCorrectly(@TempDir Path dir) throws IOException {
        writeJavaFile(dir,
                "package com.test;\n" +
                "\n" +
                "import org.foo.Bar;\n" +
                "import java.util.List;\n" +
                "import com.example.Baz;\n" +
                "import javax.sql.DataSource;\n" +
                "\n" +
                "public class Test {}\n");

        int count = helper.sortImports(dir);
        assertThat(count).isEqualTo(1);

        String result = Files.readString(dir.resolve("Test.java"));
        int javaPos = result.indexOf("import java.util.List");
        int javaxPos = result.indexOf("import javax.sql.DataSource");
        int orgPos = result.indexOf("import org.foo.Bar");
        int comPos = result.indexOf("import com.example.Baz");
        assertThat(javaPos).isLessThan(javaxPos);
        assertThat(javaxPos).isLessThan(orgPos);
        assertThat(orgPos).isLessThan(comPos);
    }

    @Test
    void sortImports_staticImportsFirst(@TempDir Path dir) throws IOException {
        writeJavaFile(dir,
                "package com.test;\n" +
                "\n" +
                "import java.util.List;\n" +
                "import static java.util.Collections.emptyList;\n" +
                "\n" +
                "public class Test {}\n");

        helper.sortImports(dir);

        String result = Files.readString(dir.resolve("Test.java"));
        int staticPos = result.indexOf("import static");
        int regularPos = result.indexOf("import java.util.List");
        assertThat(staticPos).isLessThan(regularPos);
    }

    @Test
    void sortImports_separatesGroupsWithBlankLines(@TempDir Path dir) throws IOException {
        writeJavaFile(dir,
                "package com.test;\n" +
                "\n" +
                "import org.foo.Bar;\n" +
                "import java.util.List;\n" +
                "\n" +
                "public class Test {}\n");

        helper.sortImports(dir);

        String result = Files.readString(dir.resolve("Test.java"));
        assertThat(result).contains("import java.util.List;\n\nimport org.foo.Bar;");
    }

    @Test
    void sortImports_preservesCodeOutsideImports(@TempDir Path dir) throws IOException {
        writeJavaFile(dir,
                "package com.test;\n" +
                "\n" +
                "import java.util.List;\n" +
                "\n" +
                "public class Test {\n" +
                "    // important comment\n" +
                "    void method() {}\n" +
                "}\n");

        helper.sortImports(dir);

        String result = Files.readString(dir.resolve("Test.java"));
        assertThat(result).contains("// important comment");
        assertThat(result).contains("void method()");
    }

    @Test
    void sortImports_alreadySorted_noChange(@TempDir Path dir) throws IOException {
        String original =
                "package com.test;\n" +
                "\n" +
                "import java.util.List;\n" +
                "\n" +
                "import org.foo.Bar;\n" +
                "\n" +
                "public class Test {}\n";
        writeJavaFile(dir, original);

        int count = helper.sortImports(dir);
        assertThat(count).isEqualTo(0);

        String result = Files.readString(dir.resolve("Test.java"));
        assertThat(result).isEqualTo(original);
    }

    // ---- Eclipse JDT formatter ----

    /** A minimal config with the same comment-wrapping settings as Quarkus' eclipse-format.xml. */
    private static final String FORMAT_XML = """
            <?xml version="1.0" encoding="UTF-8" standalone="no"?>
            <profiles version="21"><profile kind="CodeFormatterProfile" name="t" version="21">
            <setting id="org.eclipse.jdt.core.formatter.comment.format_javadoc_comments" value="true"/>
            <setting id="org.eclipse.jdt.core.formatter.comment.line_length" value="60"/>
            <setting id="org.eclipse.jdt.core.formatter.join_lines_in_comments" value="false"/>
            <setting id="org.eclipse.jdt.core.formatter.lineSplit" value="128"/>
            </profile></profiles>
            """;

    private static final String UNFORMATTED_JAVA = """
            package com.test;

            public class Test {
                /**
                 * <ul>
                 * <li>This javadoc line is much longer than the configured sixty column limit.</li>
                 * </ul>
                 */
                void   method( ) {}
            }
            """;

    private Path projectWithFormatConfig(Path root) throws IOException {
        Path cfg = root.resolve("independent-projects/ide-config/src/main/resources/eclipse-format.xml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, FORMAT_XML);
        return root;
    }

    @Test
    void formatJava_formatsWithTheClasspathResolvedAtGenerateTime(@TempDir Path root, @TempDir Path src)
            throws IOException {
        // Same resolution as the generator does from formatter-maven-plugin: if this classpath is
        // incomplete, JDT dies with NoClassDefFoundError and nothing gets formatted.
        DependencyResolver resolver = new DependencyResolver();
        String classpath = new BuildFileGenerator(root, root.resolve("out"), 1, resolver)
                .resolveJdtFormatterClasspath("2.27.0");
        CodeStyleHelper jdt = new CodeStyleHelper(projectWithFormatConfig(root), classpath, null);
        try {
            Path file = writeJavaFile(src, UNFORMATTED_JAVA);
            assertThat(jdt.formatJavaFiles(src)).isEqualTo(1);
            String result = Files.readString(file);
            assertThat(result).contains("void method() {");
            assertThat(result).doesNotContain("much longer than the configured sixty column limit.</li>");
        } finally {
            jdt.close();
        }
    }

    @Test
    void formatJava_isSafeWhenCalledConcurrently(@TempDir Path root, @TempDir Path src) throws IOException {
        // Modules are built in parallel and share one helper; the JDT formatter is not thread safe.
        String classpath = new BuildFileGenerator(root, root.resolve("out"), 1, new DependencyResolver())
                .resolveJdtFormatterClasspath("2.27.0");
        CodeStyleHelper jdt = new CodeStyleHelper(projectWithFormatConfig(root), classpath, null);
        try {
            java.util.List<Path> dirs = new java.util.ArrayList<>();
            for (int i = 0; i < 16; i++) {
                Path d = Files.createDirectory(src.resolve("d" + i));
                Files.writeString(d.resolve("Test" + i + ".java"), UNFORMATTED_JAVA.replace("Test", "Test" + i));
                dirs.add(d);
            }
            int total = dirs.parallelStream().mapToInt(d -> jdt.formatJavaFiles(d)).sum();
            assertThat(total).isEqualTo(16);
        } finally {
            jdt.close();
        }
    }

    @Test
    void formatKotlin_isSafeWhenCalledConcurrently(@TempDir Path root, @TempDir Path src) throws IOException {
        // Modules are built in parallel and share one helper: ktfmt's static initialisation must survive that.
        String classpath = String.join(java.io.File.pathSeparator,
                new DependencyResolver().resolveAnnotationProcessorPath("com.facebook", "ktfmt", "0.53", null));
        CodeStyleHelper helper = new CodeStyleHelper(root, null, classpath);
        try {
            java.util.List<Path> dirs = new java.util.ArrayList<>();
            for (int i = 0; i < 16; i++) {
                Path d = Files.createDirectory(src.resolve("d" + i));
                Files.writeString(d.resolve("T" + i + ".kt"), "package   t\nfun   f( ) = 1\n");
                dirs.add(d);
            }
            int total = dirs.parallelStream().mapToInt(d -> helper.formatKotlinFiles(d)).sum();
            assertThat(total).isEqualTo(16);
        } finally {
            helper.close();
        }
    }

    @Test
    void formatJava_incompleteClasspathFailsLoudly(@TempDir Path root, @TempDir Path src) throws IOException {
        // Only the four "obvious" jars: JDT cannot parse. Must be an error, never a silent skip.
        DependencyResolver resolver = new DependencyResolver();
        String full = new BuildFileGenerator(root, root.resolve("out"), 1, resolver)
                .resolveJdtFormatterClasspath("2.27.0");
        String partial = java.util.Arrays.stream(full.split(java.io.File.pathSeparator))
                .filter(p -> {
                    String n = Path.of(p).getFileName().toString();
                    return n.startsWith("org.eclipse.jdt.core-") || n.startsWith("ecj-")
                            || n.startsWith("org.eclipse.text-") || n.startsWith("org.eclipse.equinox.common-");
                })
                .collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator));
        CodeStyleHelper jdt = new CodeStyleHelper(projectWithFormatConfig(root), partial, null);
        try {
            writeJavaFile(src, UNFORMATTED_JAVA);
            assertThatThrownBy(() -> jdt.formatJavaFiles(src))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Test.java");
        } finally {
            jdt.close();
        }
    }

    @Test
    void formatJava_missingJarsFailLoudly(@TempDir Path root, @TempDir Path src) throws IOException {
        CodeStyleHelper jdt = new CodeStyleHelper(projectWithFormatConfig(root), root.resolve("nope.jar").toString(), null);
        writeJavaFile(src, UNFORMATTED_JAVA);
        assertThatThrownBy(() -> jdt.formatJavaFiles(src))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("initialization failed");
    }

    @Test
    void formatJava_nullClasspathNeverPicksJarsFromTheLocalRepository(@TempDir Path root, @TempDir Path src,
            @TempDir Path fakeRepo) throws IOException {
        // Two versions of every JDT jar in the local repository: the formatter must use neither, there is
        // no "any version will do" fallback. The jar files are empty, so using one would be a different error.
        for (String v : new String[] { "1.0", "2.0" }) {
            for (String[] ga : new String[][] { { "org/eclipse/jdt", "org.eclipse.jdt.core" }, { "org/eclipse/jdt", "ecj" },
                    { "org/eclipse/platform", "org.eclipse.text" }, { "org/eclipse/platform", "org.eclipse.equinox.common" } }) {
                Path dir = Files.createDirectories(fakeRepo.resolve(ga[0]).resolve(ga[1]).resolve(v));
                Files.write(dir.resolve(ga[1] + "-" + v + ".jar"), new byte[0]);
            }
        }
        String previous = System.getProperty("maven.repo.local");
        System.setProperty("maven.repo.local", fakeRepo.toString());
        try {
            CodeStyleHelper jdt = new CodeStyleHelper(projectWithFormatConfig(root), null, null);
            writeJavaFile(src, UNFORMATTED_JAVA);
            assertThatThrownBy(() -> jdt.formatJavaFiles(src))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("jars not found")
                    .hasMessageContaining("found 0 of the 4");
        } finally {
            if (previous == null) System.clearProperty("maven.repo.local");
            else System.setProperty("maven.repo.local", previous);
        }
    }

    @Test
    void formatKotlin_nullClasspathNeverPicksJarsFromTheLocalRepository(@TempDir Path root, @TempDir Path src,
            @TempDir Path fakeRepo) throws IOException {
        for (String v : new String[] { "1.0", "2.0" }) {
            Path dir = Files.createDirectories(fakeRepo.resolve("com/facebook/ktfmt").resolve(v));
            Files.write(dir.resolve("ktfmt-" + v + ".jar"), new byte[0]);
        }
        String previous = System.getProperty("maven.repo.local");
        System.setProperty("maven.repo.local", fakeRepo.toString());
        try {
            CodeStyleHelper kt = new CodeStyleHelper(root, null, null);
            Files.writeString(src.resolve("T.kt"), "package   t\nfun   f( ) = 1\n");
            assertThatThrownBy(() -> kt.formatKotlinFiles(src))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("ktfmt jars not found");
        } finally {
            if (previous == null) System.clearProperty("maven.repo.local");
            else System.setProperty("maven.repo.local", previous);
        }
    }

    @Test
    void formatJava_noFormatConfigInProjectIsNotAnError(@TempDir Path root, @TempDir Path src) throws IOException {
        CodeStyleHelper jdt = new CodeStyleHelper(root, null, null);
        writeJavaFile(src, UNFORMATTED_JAVA);
        assertThat(jdt.formatJavaFiles(src)).isZero();
    }

    @Test
    void formatJava_unwalkableSourceDirFailsLoudly(@TempDir Path root, @TempDir Path src) throws IOException {
        CodeStyleHelper jdt = new CodeStyleHelper(root, null, null);
        Path locked = Files.createDirectory(src.resolve("locked"));
        writeJavaFile(locked, UNFORMATTED_JAVA);
        assumeTrue(locked.toFile().setReadable(false) && !Files.isReadable(locked), "cannot make dir unreadable (root?)");
        try {
            assertThatThrownBy(() -> jdt.formatJavaFiles(locked))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Cannot list source directory");
        } finally {
            locked.toFile().setReadable(true);
        }
    }

    // ---- atomic rewrite of user sources ----

    private static final String UNSORTED_IMPORTS = "package com.test;\n\nimport org.foo.Bar;\nimport java.util.List;\n\npublic class Test {}\n";

    private static void assertNoTempLeft(Path dir) throws IOException {
        try (var files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactly("Test.java");
        }
    }

    @Test
    void sortImports_rewriteKeepsPermissionsAndLeavesNoTemp(@TempDir Path dir) throws IOException {
        Path file = writeJavaFile(dir, UNSORTED_IMPORTS);
        Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-x---"));
        java.nio.file.attribute.FileTime old = java.nio.file.attribute.FileTime.fromMillis(1_000_000_000L);
        Files.setLastModifiedTime(file, old);

        assertThat(helper.sortImports(dir)).isEqualTo(1);

        assertThat(Files.readString(file)).contains("import java.util.List;\n\nimport org.foo.Bar;");
        assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
                .isEqualTo("rwxr-x---");
        assertThat(Files.getLastModifiedTime(file)).isGreaterThan(old);
        assertNoTempLeft(dir);
    }

    @Test
    void sortImports_unchangedFileIsNotRewritten(@TempDir Path dir) throws IOException {
        Path file = writeJavaFile(dir, "package com.test;\n\nimport java.util.List;\n\npublic class Test {}\n");
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_000_000_000L));
        Object key = Files.readAttributes(file, "unix:ino").get("ino");

        assertThat(helper.sortImports(dir)).isZero();

        assertThat(Files.getLastModifiedTime(file).toMillis()).isEqualTo(1_000_000_000L);
        assertThat(Files.readAttributes(file, "unix:ino").get("ino")).isEqualTo(key);
        assertNoTempLeft(dir);
    }

    @Test
    void sortImports_failedWriteLeavesOriginalIntact(@TempDir Path dir) throws IOException {
        // A read-only directory refuses the sibling temp file: the original (itself writable, so an
        // in-place write would succeed and could be truncated) must be untouched and nothing left behind.
        Path file = writeJavaFile(dir, UNSORTED_IMPORTS);
        assumeTrue(dir.toFile().setWritable(false) && !Files.isWritable(dir), "cannot make dir read-only (root?)");
        try {
            assertThatThrownBy(() -> helper.sortImports(dir)).isInstanceOf(RuntimeException.class);
            assertThat(Files.readString(file)).isEqualTo(UNSORTED_IMPORTS);
        } finally {
            dir.toFile().setWritable(true);
        }
        assertNoTempLeft(dir);
    }

    @Test
    void formatJava_rewriteKeepsPermissionsAndLeavesNoTemp(@TempDir Path root, @TempDir Path src) throws IOException {
        String classpath = new BuildFileGenerator(root, root.resolve("out"), 1, new DependencyResolver())
                .resolveJdtFormatterClasspath("2.27.0");
        CodeStyleHelper jdt = new CodeStyleHelper(projectWithFormatConfig(root), classpath, null);
        try {
            Path file = writeJavaFile(src, UNFORMATTED_JAVA);
            Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr--"));
            assertThat(jdt.formatJavaFiles(src)).isEqualTo(1);
            assertThat(Files.readString(file)).contains("void method() {");
            assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
                    .isEqualTo("rwxr-xr--");
            assertNoTempLeft(src);
            // second run: unchanged, not rewritten
            Object ino = Files.readAttributes(file, "unix:ino").get("ino");
            assertThat(jdt.formatJavaFiles(src)).isZero();
            assertThat(Files.readAttributes(file, "unix:ino").get("ino")).isEqualTo(ino);
        } finally {
            jdt.close();
        }
    }
}
