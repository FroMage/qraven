package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.ModuleInputs;
import io.github.fromage.qraven.hardcoded.runtime.BuildOrchestrator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The parallel check of all the modules gives what checking them one after the other gives. */
class ParallelChangedCheckTest {

    private static final long ARTIFACT_MTIME = 1_700_000_000_000L;

    @TempDir
    Path root;

    /** The previous implementation of ModuleInputs.changedSince, kept as the oracle. */
    private static String oracle(ModuleInputs in, long mtime) {
        for (Path input : in.jarInputs()) {
            if (oracleNewer(input, mtime)) return "jar inputs newer";
        }
        Path b = in.baseDir();
        if (oracleNewer(b.resolve("src/main/java"), mtime)) return "sources newer";
        if (in.kotlin() && oracleNewer(b.resolve("src/main/kotlin"), mtime)) return "kotlin sources newer";
        for (String dir : in.resourceDirs()) {
            if (oracleNewer(b.resolve(dir), mtime)) return "resources newer in " + dir;
        }
        if (in.protobuf() && oracleNewer(b.resolve("src/main/proto"), mtime)) return "protobuf sources newer";
        if (in.antlr() && oracleNewer(b.resolve("src/main/antlr4"), mtime)) return "antlr sources newer";
        if (in.testJava() && oracleNewer(b.resolve("src/test/java"), mtime)) return "test sources newer";
        if (in.testKotlin() && oracleNewer(b.resolve("src/test/kotlin"), mtime)) return "test kotlin sources newer";
        if (in.testProtobuf() && oracleNewer(b.resolve("src/test/proto"), mtime)) return "test protobuf sources newer";
        try {
            if (Files.getLastModifiedTime(in.pomFile()).toMillis() > mtime) return "pom newer";
        } catch (IOException e) {
            return "unreadable: " + e;
        }
        return null;
    }

    private static boolean oracleNewer(Path dir, long mtime) {
        if (!Files.isDirectory(dir)) return false;
        try (var stream = Files.walk(dir)) {
            return stream.anyMatch((Predicate<Path>) p -> {
                try {
                    return Files.getLastModifiedTime(p).toMillis() > mtime;
                } catch (IOException e) {
                    return true;
                }
            });
        } catch (IOException e) {
            return true;
        }
    }

    private static void touch(Path p, long mtime) throws IOException {
        Files.setLastModifiedTime(p, FileTime.fromMillis(mtime));
    }

    private static void file(Path p, long mtime) throws IOException {
        Files.createDirectories(p.getParent());
        Files.writeString(p, "x");
        touch(p, mtime);
    }

    /** An up-to-date module: every file and directory older than the artifact. */
    private ModuleInputs upToDate(String name, Random r) throws IOException {
        Path base = root.resolve(name);
        long old = ARTIFACT_MTIME - 10_000;
        List<String> dirs = List.of("src/main/java", "src/main/kotlin", "src/main/resources", "src/main/proto",
                "src/main/antlr4", "src/test/java", "src/test/kotlin", "src/test/proto", "classes-jar");
        for (String d : dirs) {
            int files = r.nextInt(4);
            for (int i = 0; i < files; i++) {
                file(base.resolve(d).resolve("p" + r.nextInt(3)).resolve("F" + i + ".txt"), old);
            }
            Files.createDirectories(base.resolve(d));
        }
        file(base.resolve("pom.xml"), old);
        // directories last, since adding a file changes them
        List<Path> directories;
        try (var s = Files.walk(base)) {
            directories = s.filter(Files::isDirectory).toList();
        }
        for (Path p : directories) touch(p, old);
        return new ModuleInputs(base, base.resolve("pom.xml"), r.nextBoolean(), r.nextBoolean(), r.nextBoolean(),
                r.nextBoolean(), r.nextBoolean(), r.nextBoolean(), List.of("src/main/resources", "src/missing"),
                List.of(base.resolve("classes-jar")));
    }

    /** Applies one random change. */
    private void mutate(ModuleInputs in, Random r) throws IOException {
        Path base = in.baseDir();
        List<Path> all = new ArrayList<>();
        try (var s = Files.walk(base)) {
            s.forEach(all::add);
        }
        Path victim = all.get(r.nextInt(all.size()));
        Path dir = Files.isDirectory(victim) ? victim : victim.getParent();
        switch (r.nextInt(6)) {
            case 0 -> touch(victim, ARTIFACT_MTIME + 1 + r.nextInt(5000)); // newer file, dir or pom
            case 1 -> touch(victim, ARTIFACT_MTIME); // exactly equal: not newer
            case 2 -> { // deleted file
                if (Files.isRegularFile(victim)) Files.delete(victim);
            }
            case 3 -> // dangling symlink: unreadable
                Files.createSymbolicLink(dir.resolve("dangling" + r.nextInt(1000)), base.resolve("nope"));
            case 4 -> { // symlink to a newer or older file
                Path target = root.resolve("target-" + r.nextInt(1_000_000));
                file(target, r.nextBoolean() ? ARTIFACT_MTIME + 5 : ARTIFACT_MTIME - 5);
                Path link = dir.resolve("link" + r.nextInt(1000));
                if (!Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.createSymbolicLink(link, target);
            }
            default -> {
                if (victim.equals(in.pomFile())) Files.delete(victim); // unreadable pom
            }
        }
    }

    @Test
    void randomTreesGiveTheSameResultAsTheSerialAlgorithm() throws Exception {
        Random r = new Random(29);
        List<ModuleInputs> modules = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            ModuleInputs m = upToDate("m" + i, r);
            modules.add(m);
            int changes = r.nextInt(3);
            for (int c = 0; c < changes; c++) {
                try {
                    mutate(m, r);
                } catch (java.nio.file.FileAlreadyExistsException e) {
                    // same random name twice: skip
                }
            }
        }
        List<String> serial = modules.stream().map(m -> oracle(m, ARTIFACT_MTIME)).toList();
        assertThat(serial).as("fixture has both changed and unchanged modules").contains((String) null)
                .anyMatch(x -> x != null);
        // the new per-module check gives the oracle's answer (same reason, in particular)
        assertThat(modules.stream().map(m -> m.changedSince(ARTIFACT_MTIME)).toList()).isEqualTo(serial);
        for (int threads : new int[] {1, 2, 4, 12, 500}) {
            List<String> parallel = BuildOrchestrator.checkInParallel(modules, m -> m.changedSince(ARTIFACT_MTIME), threads);
            assertThat(parallel).as("threads=" + threads).isEqualTo(serial);
        }
    }

    @Test
    void upToDateTreeHasNoChangedModule() throws Exception {
        Random r = new Random(1);
        List<ModuleInputs> modules = new ArrayList<>();
        for (int i = 0; i < 60; i++) modules.add(upToDate("u" + i, r));
        List<String> result = BuildOrchestrator.checkInParallel(modules, m -> m.changedSince(ARTIFACT_MTIME), 8);
        assertThat(result).hasSize(60).containsOnlyNulls();
    }

    @Test
    void allDirtyTreeHasEveryModuleChanged() throws Exception {
        Random r = new Random(2);
        List<ModuleInputs> modules = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            ModuleInputs m = upToDate("d" + i, r);
            touch(m.pomFile(), ARTIFACT_MTIME + 100);
            modules.add(m);
        }
        List<String> result = BuildOrchestrator.checkInParallel(modules, m -> m.changedSince(ARTIFACT_MTIME), 8);
        assertThat(result).hasSize(60).doesNotContainNull();
        assertThat(result).isEqualTo(modules.stream().map(m -> oracle(m, ARTIFACT_MTIME)).toList());
    }

    @Test
    void unreadableEntryCountsAsChanged() throws Exception {
        ModuleInputs m = upToDate("unreadable", new Random(3));
        Files.createSymbolicLink(m.baseDir().resolve("src/main/java/broken"), m.baseDir().resolve("does-not-exist"));
        ModuleInputs fine = upToDate("fine", new Random(4));
        List<String> result = BuildOrchestrator.checkInParallel(List.of(m, fine, m), x -> x.changedSince(ARTIFACT_MTIME), 4);
        assertThat(result.get(0)).isEqualTo("sources newer");
        assertThat(result.get(1)).isNull();
        assertThat(result.get(2)).isEqualTo("sources newer");
    }

    @Test
    void unreadablePomCountsAsChanged() throws Exception {
        ModuleInputs m = upToDate("nopom", new Random(5));
        Files.delete(m.pomFile());
        assertThat(m.changedSince(ARTIFACT_MTIME)).startsWith("unreadable: ");
    }

    @Test
    void pomOnlyModuleIsCheckedByItsPom() throws Exception {
        Path base = root.resolve("parent");
        file(base.resolve("pom.xml"), ARTIFACT_MTIME - 1);
        ModuleInputs m = new ModuleInputs(base, base.resolve("pom.xml"), false, false, false, false, false, false,
                List.of(), List.of());
        assertThat(m.changedSince(ARTIFACT_MTIME)).isNull();
        touch(base.resolve("pom.xml"), ARTIFACT_MTIME + 1);
        assertThat(m.changedSince(ARTIFACT_MTIME)).isEqualTo("pom newer");
    }

    @Test
    void testOnlyChangeIsDetected() throws Exception {
        ModuleInputs m = new ModuleInputs(root.resolve("t"), root.resolve("t/pom.xml"), false, true, false, false, false,
                false, List.of(), List.of());
        file(root.resolve("t/pom.xml"), ARTIFACT_MTIME - 1);
        file(root.resolve("t/src/main/java/A.java"), ARTIFACT_MTIME - 1);
        file(root.resolve("t/src/test/java/ATest.java"), ARTIFACT_MTIME + 1);
        touch(root.resolve("t/src/main/java"), ARTIFACT_MTIME - 1);
        assertThat(m.changedSince(ARTIFACT_MTIME)).isEqualTo("test sources newer");
    }

    @Test
    void resultOrderIsTheOrderOfTheItems() {
        List<Integer> items = new ArrayList<>();
        for (int i = 0; i < 200; i++) items.add(i);
        List<String> result = BuildOrchestrator.checkInParallel(items, i -> {
            if (i % 7 == 0) Thread.yield();
            return "r" + i;
        }, 8);
        assertThat(result).isEqualTo(items.stream().map(i -> "r" + i).toList());
    }

    @Test
    void anExceptionInAWorkerIsNotSwallowed() {
        AtomicInteger calls = new AtomicInteger();
        List<Integer> items = List.of(1, 2, 3, 4, 5, 6);
        assertThatThrownBy(() -> BuildOrchestrator.checkInParallel(items, i -> {
            calls.incrementAndGet();
            if (i == 4) throw new IllegalStateException("boom " + i);
            return null;
        }, 3)).isInstanceOf(IllegalStateException.class).hasMessage("boom 4");
        assertThatThrownBy(() -> BuildOrchestrator.checkInParallel(items, i -> {
            throw new IllegalStateException("serial");
        }, 1)).isInstanceOf(IllegalStateException.class).hasMessage("serial");
    }
}
