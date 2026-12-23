package io.github.fromage.qraven.hardcoded.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.fromage.qraven.hardcoded.BuildFileGenerator;
import io.github.fromage.qraven.hardcoded.DependencyResolver;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The skip cache of the formatter and the import sorter (issue #26): what is skipped, what is not, and that the
 * sources end up the same as without it. Hermetic: the formatter jars come from the test repository.
 */
class FormatSkipCacheTest {

    private static final String FORMAT_XML = """
            <?xml version="1.0" encoding="UTF-8" standalone="no"?>
            <profiles version="21">
            <profile kind="CodeFormatterProfile" name="t" version="21">
            <setting id="org.eclipse.jdt.core.formatter.lineSplit" value="LINE_LENGTH"/>
            <setting id="org.eclipse.jdt.core.formatter.tabulation.char" value="space"/>
            <setting id="org.eclipse.jdt.core.formatter.tabulation.size" value="4"/>
            <setting id="org.eclipse.jdt.core.formatter.comment.line_length" value="60"/>
            </profile>
            </profiles>
            """;

    private static final String UNFORMATTED = "package com.test;\n\npublic class %s {\n    void   method( ) {}\n}\n";
    private static final String FORMATTED = "package com.test;\n\npublic class %s {\n    void method() {\n    }\n}\n";
    private static final FileTime OLD = FileTime.fromMillis(1_600_000_000_000L);

    private static final long FAR_FUTURE = 4_000_000_000_000L;

    private static String jdtClasspath;

    @BeforeAll
    static void resolveJars(@TempDir Path scratch) {
        jdtClasspath = new BuildFileGenerator(scratch, scratch.resolve("out"), 1, new DependencyResolver())
                .resolveJdtFormatterClasspath("2.27.0");
    }

    // ---- helpers ----

    private static Path project(Path root, String lineLength) throws IOException {
        Path cfg = root.resolve("independent-projects/ide-config/src/main/resources/eclipse-format.xml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, FORMAT_XML.replace("LINE_LENGTH", lineLength));
        return root;
    }

    /** A new helper per run, as every build is a new JVM. */
    private static CodeStyleHelper helper(Path root, String classpath) {
        CodeStyleHelper h = new CodeStyleHelper(root, classpath, null);
        h.clock = () -> FAR_FUTURE; // nothing is racy, whatever the real time and the mtime of a rewrite
        return h;
    }

    private static Path write(Path dir, String name, String content, FileTime mtime) throws IOException {
        Path f = dir.resolve(name);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
        Files.setLastModifiedTime(f, mtime);
        return f;
    }

    private static Object inode(Path f) throws IOException {
        return Files.readAttributes(f, "unix:ino").get("ino");
    }

    private static CodeStyleHelper.FormatResult run(Path root, String classpath, Path cache, boolean sort, Path src) {
        CodeStyleHelper h = helper(root, classpath);
        try {
            return h.formatJavaFiles(cache, sort, src);
        } finally {
            h.close();
        }
    }

    // ---- skipping ----

    @Test
    void unchangedFormattedFileIsSkippedOnTheSecondRun(@TempDir Path root, @TempDir Path src) throws IOException {
        project(root, "80");
        Path cache = root.resolve("target/qraven/cache.txt");
        Path file = write(src, "A.java", UNFORMATTED.formatted("A"), OLD);

        assertThat(run(root, jdtClasspath, cache, false, src)).isEqualTo(new CodeStyleHelper.FormatResult(1, 0, 1));
        assertThat(file).hasContent(FORMATTED.formatted("A"));
        FileTime mtime = Files.getLastModifiedTime(file);
        Object ino = inode(file);

        assertThat(run(root, jdtClasspath, cache, false, src)).isEqualTo(new CodeStyleHelper.FormatResult(1, 1, 0));
        assertThat(Files.getLastModifiedTime(file)).isEqualTo(mtime);
        assertThat(inode(file)).isEqualTo(ino);
    }

    @Test
    void alreadyFormattedFileIsNeverRewritten(@TempDir Path root, @TempDir Path src) throws IOException {
        project(root, "80");
        Path cache = root.resolve("target/qraven/cache.txt");
        Path file = write(src, "A.java", FORMATTED.formatted("A"), OLD);
        Object ino = inode(file);

        for (int run = 0; run < 3; run++) {
            CodeStyleHelper.FormatResult r = run(root, jdtClasspath, cache, true, src);
            assertThat(r.rewritten()).isZero();
            assertThat(r.skipped()).isEqualTo(run == 0 ? 0 : 1);
            assertThat(Files.getLastModifiedTime(file)).isEqualTo(OLD);
            assertThat(inode(file)).isEqualTo(ino);
        }
    }

    @Test
    void editedFileIsFormattedAgainAndTheOthersStaySkipped(@TempDir Path root, @TempDir Path src) throws IOException {
        project(root, "80");
        Path cache = root.resolve("target/qraven/cache.txt");
        write(src, "A.java", FORMATTED.formatted("A"), OLD);
        Path b = write(src, "sub/B.java", FORMATTED.formatted("B"), OLD);
        run(root, jdtClasspath, cache, false, src);

        // same size, other content, other mtime
        write(src, "sub/B.java", UNFORMATTED.formatted("B").replace("void   method", "void  method "), FileTime.fromMillis(1_600_000_100_000L));

        CodeStyleHelper.FormatResult r = run(root, jdtClasspath, cache, false, src);
        assertThat(r).isEqualTo(new CodeStyleHelper.FormatResult(2, 1, 1));
        assertThat(b).hasContent(FORMATTED.formatted("B"));
    }

    @Test
    void sameSizeAndContentEditWithANewMtimeIsNotSkipped(@TempDir Path root, @TempDir Path src) throws IOException {
        project(root, "80");
        Path cache = root.resolve("target/qraven/cache.txt");
        Path a = write(src, "A.java", FORMATTED.formatted("A"), OLD);
        run(root, jdtClasspath, cache, false, src);

        // only the mtime changes: re-verified (and found formatted), not skipped
        Files.setLastModifiedTime(a, FileTime.fromMillis(1_600_000_200_000L));
        assertThat(run(root, jdtClasspath, cache, false, src)).isEqualTo(new CodeStyleHelper.FormatResult(1, 0, 0));
        assertThat(run(root, jdtClasspath, cache, false, src)).isEqualTo(new CodeStyleHelper.FormatResult(1, 1, 0));
    }

    @Test
    void deletedFilesLeaveTheCache(@TempDir Path root, @TempDir Path src) throws IOException {
        project(root, "80");
        Path cache = root.resolve("target/qraven/cache.txt");
        write(src, "A.java", FORMATTED.formatted("A"), OLD);
        Path b = write(src, "B.java", FORMATTED.formatted("B"), OLD);
        run(root, jdtClasspath, cache, false, src);
        Files.delete(b);
        run(root, jdtClasspath, cache, false, src);
        assertThat(Files.readAllLines(cache)).hasSize(3); // magic, key, A
    }

    /**
     * The racy-timestamp rule with its default window, on a clock the test sets: independent of the real time and of
     * how long the formatter takes to start.
     */
    @Test
    void aFileModifiedWithinTheDefaultWindowIsNotRecordedAndAnOlderOneIs(@TempDir Path root, @TempDir Path src)
            throws IOException {
        project(root, "80");
        Path cache = root.resolve("target/qraven/cache.txt");
        long mtime = 1_700_000_000_000L;
        write(src, "A.java", FORMATTED.formatted("A"), FileTime.fromMillis(mtime));
        for (long now : new long[] {mtime + 100, mtime + 999}) { // within the 1 s window
            for (int i = 0; i < 2; i++) {
                assertThat(runAt(root, cache, src, now)).isEqualTo(new CodeStyleHelper.FormatResult(1, 0, 0));
            }
        }
        // as old as the window: recorded by the first run, skipped by the second
        assertThat(runAt(root, cache, src, mtime + 1000)).isEqualTo(new CodeStyleHelper.FormatResult(1, 0, 0));
        assertThat(runAt(root, cache, src, mtime + 5000)).isEqualTo(new CodeStyleHelper.FormatResult(1, 1, 0));
    }

    private static CodeStyleHelper.FormatResult runAt(Path root, Path cache, Path src, long now) {
        CodeStyleHelper h = new CodeStyleHelper(root, jdtClasspath, null); // default window
        h.clock = () -> now;
        try {
            return h.formatJavaFiles(cache, false, src);
        } finally {
            h.close();
        }
    }

    @Test
    void rewrittenFileIsRecordedWithItsAttributesAfterTheRewrite(@TempDir Path root, @TempDir Path src)
            throws IOException {
        project(root, "80");
        Path cache = root.resolve("target/qraven/cache.txt");
        Path file = write(src, "A.java", UNFORMATTED.formatted("A"), OLD);
        run(root, jdtClasspath, cache, false, src);
        long after = Files.getLastModifiedTime(file).to(java.util.concurrent.TimeUnit.NANOSECONDS);
        assertThat(after).isGreaterThan(OLD.to(java.util.concurrent.TimeUnit.NANOSECONDS));
        assertThat(Files.readAllLines(cache).get(2))
                .isEqualTo(Files.size(file) + "\t" + after + "\tA.java");
    }

    // ---- what invalidates the cache ----

    @Test
    void changedFormatterConfigFormatsEverythingAgain(@TempDir Path root, @TempDir Path src) throws IOException {
        project(root, "80");
        Path cache = root.resolve("target/qraven/cache.txt");
        write(src, "A.java", FORMATTED.formatted("A"), OLD);
        write(src, "B.java", FORMATTED.formatted("B"), OLD);
        run(root, jdtClasspath, cache, false, src);
        assertThat(run(root, jdtClasspath, cache, false, src).skipped()).isEqualTo(2);

        project(root, "100"); // a setting of eclipse-format.xml changes
        assertThat(run(root, jdtClasspath, cache, false, src)).isEqualTo(new CodeStyleHelper.FormatResult(2, 0, 0));
        assertThat(run(root, jdtClasspath, cache, false, src).skipped()).isEqualTo(2);
    }

    @Test
    void changedImportSortingConfigFormatsEverythingAgain(@TempDir Path root, @TempDir Path src) throws IOException {
        project(root, "80");
        Path cache = root.resolve("target/qraven/cache.txt");
        write(src, "A.java", FORMATTED.formatted("A"), OLD);
        run(root, jdtClasspath, cache, false, src);
        assertThat(run(root, jdtClasspath, cache, true, src).skipped()).isZero();
        assertThat(run(root, jdtClasspath, cache, true, src).skipped()).isEqualTo(1);
    }

    @Test
    void changedToolVersionFormatsEverythingAgain(@TempDir Path root, @TempDir Path src, @TempDir Path otherJars)
            throws IOException {
        project(root, "80");
        Path cache = root.resolve("target/qraven/cache.txt");
        write(src, "A.java", FORMATTED.formatted("A"), OLD);
        run(root, jdtClasspath, cache, false, src);
        assertThat(run(root, jdtClasspath, cache, false, src).skipped()).isEqualTo(1);

        // the same jars under other paths, as another formatter version would be
        List<String> moved = new ArrayList<>();
        for (String p : jdtClasspath.split(File.pathSeparator)) {
            Path copy = otherJars.resolve("v2").resolve(Path.of(p).getFileName());
            Files.createDirectories(copy.getParent());
            Files.copy(Path.of(p), copy, StandardCopyOption.REPLACE_EXISTING);
            moved.add(copy.toString());
        }
        String v2 = String.join(File.pathSeparator, moved);
        assertThat(run(root, v2, cache, false, src).skipped()).isZero();
        assertThat(run(root, v2, cache, false, src).skipped()).isEqualTo(1);

        // a jar replaced in place (SNAPSHOT) counts too
        Path first = Path.of(moved.get(0));
        Files.setLastModifiedTime(first, FileTime.fromMillis(1_500_000_000_000L));
        assertThat(run(root, v2, cache, false, src).skipped()).isZero();
    }

    // ---- a cache that cannot be used never fails the build ----

    @Test
    void corruptOrOldCachesAreIgnoredAndReplaced(@TempDir Path root, @TempDir Path src) throws IOException {
        project(root, "80");
        Path cache = root.resolve("target/qraven/cache.txt");
        Path file = write(src, "A.java", UNFORMATTED.formatted("A"), OLD);
        run(root, jdtClasspath, cache, false, src);
        List<String> valid = Files.readAllLines(cache);

        byte[][] garbage = {
            new byte[0],
            new byte[] {(byte) 0xff, (byte) 0xfe, 0, 1, 2, (byte) 0x80},
            "qraven-format-cache/0\nold\n1\t2\tA.java\n".getBytes(),
            (valid.get(0) + "\n" + valid.get(1) + "\nnot-a-number\tx\tA.java\n").getBytes(),
            (valid.get(0) + "\n" + valid.get(1) + "\ntruncated").getBytes(),
        };
        for (byte[] bytes : garbage) {
            Files.write(cache, bytes);
            // the file is formatted already; it is checked again, not skipped, and the cache is valid again
            assertThat(run(root, jdtClasspath, cache, false, src)).isEqualTo(new CodeStyleHelper.FormatResult(1, 0, 0));
            assertThat(file).hasContent(FORMATTED.formatted("A"));
            assertThat(run(root, jdtClasspath, cache, false, src).skipped()).isEqualTo(1);
        }
    }

    @Test
    void anUnwritableCacheLocationIsNotAnError(@TempDir Path root, @TempDir Path src) throws IOException {
        project(root, "80");
        Path blocker = Files.writeString(root.resolve("blocker"), "a file, not a directory");
        write(src, "A.java", UNFORMATTED.formatted("A"), OLD);
        CodeStyleHelper.FormatResult r = run(root, jdtClasspath, blocker.resolve("cache.txt"), false, src);
        assertThat(r).isEqualTo(new CodeStyleHelper.FormatResult(1, 0, 1));
        assertThat(src.resolve("A.java")).hasContent(FORMATTED.formatted("A"));
    }

    @Test
    void noCacheFileMeansNoCache(@TempDir Path root, @TempDir Path src) throws IOException {
        project(root, "80");
        write(src, "A.java", FORMATTED.formatted("A"), OLD);
        for (int i = 0; i < 2; i++) {
            assertThat(run(root, jdtClasspath, null, false, src).skipped()).isZero();
        }
    }

    // ---- the output does not depend on the cache ----

    @Test
    void sourcesAreIdenticalWithAndWithoutTheCache(@TempDir Path root, @TempDir Path withCache,
            @TempDir Path without) throws IOException {
        project(root, "80");
        Path cache = root.resolve("target/qraven/cache.txt");
        String unsorted = "package com.test;\n\nimport org.foo.Bar;\nimport java.util.List;\n\npublic class %s {\n    void   m( ) {}\n}\n";
        String[][] files = {
            {"A.java", UNFORMATTED.formatted("A")},
            {"p/B.java", FORMATTED.formatted("B")},
            {"p/q/C.java", unsorted.formatted("C")},
            {"D.java", "package com.test;\n\nclass D {  }\n"},
            {"E.java", ""},
        };
        for (Path dir : new Path[] {withCache, without}) {
            for (String[] f : files) write(dir, f[0], f[1], OLD);
        }
        for (int build = 0; build < 3; build++) {
            if (build == 2) { // an edit between the builds, the same in both trees
                for (Path dir : new Path[] {withCache, without}) {
                    write(dir, "p/B.java", UNFORMATTED.formatted("B"), FileTime.fromMillis(1_600_000_300_000L));
                }
            }
            run(root, jdtClasspath, cache, true, withCache);
            run(root, jdtClasspath, null, true, without);
            assertThat(snapshot(withCache)).isEqualTo(snapshot(without));
        }
        assertThat(withCache.resolve("p/q/C.java")).content().contains("import java.util.List;\n\nimport org.foo.Bar;");
    }

    private static List<String> snapshot(Path dir) throws IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile).sorted().map(f -> {
                try {
                    return dir.relativize(f) + "=" + Files.readString(f);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }).collect(Collectors.toList());
        }
    }

    // ---- without an Eclipse config (import sorting only), and Kotlin ----

    @Test
    void importSortingAloneIsCachedToo(@TempDir Path root, @TempDir Path src) throws IOException {
        Path cache = root.resolve("target/qraven/cache.txt");
        Path file = write(src, "A.java", "package com.test;\n\nimport org.foo.Bar;\nimport java.util.List;\n\npublic class A {}\n", OLD);
        assertThat(run(root, null, cache, true, src)).isEqualTo(new CodeStyleHelper.FormatResult(1, 0, 1));
        assertThat(file).content().contains("import java.util.List;\n\nimport org.foo.Bar;");
        assertThat(run(root, null, cache, true, src)).isEqualTo(new CodeStyleHelper.FormatResult(1, 1, 0));
    }

    @Test
    void kotlinFilesAreSkippedOnTheSecondRun(@TempDir Path root, @TempDir Path src) throws IOException {
        String classpath = String.join(File.pathSeparator,
                new DependencyResolver().resolveAnnotationProcessorPath("com.facebook", "ktfmt", "0.53", null));
        Path cache = root.resolve("target/qraven/kt.txt");
        Path file = write(src, "T.kt", "package   t\nfun   f( ) = 1\n", OLD);
        for (int i = 0; i < 3; i++) {
            CodeStyleHelper h = new CodeStyleHelper(root, null, classpath);
            h.clock = () -> FAR_FUTURE;
            try {
                CodeStyleHelper.FormatResult r = h.formatKotlinFiles(cache, src);
                assertThat(r).isEqualTo(i == 0 ? new CodeStyleHelper.FormatResult(1, 0, 1)
                        : new CodeStyleHelper.FormatResult(1, 1, 0));
            } finally {
                h.close();
            }
        }
        assertThat(file).hasContent("package t\nfun f() = 1\n");
    }
}
