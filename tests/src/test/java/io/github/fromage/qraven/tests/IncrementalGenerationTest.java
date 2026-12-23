package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.QravenCli;
import io.github.fromage.qraven.hardcoded.StateStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The oracle for incremental generation: after any edit, what {@code --incremental} produces must be exactly what a
 * full regeneration produces. Each scenario generates a project, edits it, regenerates incrementally, snapshots the
 * result, regenerates everything in the same directory and snapshots again; the two must be identical.
 */
class IncrementalGenerationTest {

    private static final Path TEST_PROJECTS = Path.of(System.getProperty("user.dir")).getParent()
            .resolve("test-projects");

    private record Run(int exit, String output) {
    }

    private interface Edit {
        void apply(Path project) throws Exception;
    }

    // ---------------------------------------------------------------- running qraven

    private static Run cli(Path project, List<String> jvmArgs, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), TestEnv.HOME_ARG));
        cmd.addAll(jvmArgs);
        // generation only, unless the test asks for a real build with "+build"
        List<String> arguments = new ArrayList<>(List.of(args));
        boolean build = arguments.remove("+build");
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), QravenCli.class.getName(),
                "-p", project.toString()));
        if (!build) {
            cmd.add("-nb");
        }
        cmd.addAll(arguments);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes()).replaceAll("\u001B\\[[;\\d]*[A-Za-z]", "");
        return new Run(p.waitFor(), output);
    }

    private static Run cli(Path project, String... args) throws Exception {
        return cli(project, List.of(), args);
    }

    private static Path copyProject(String name, Path to) throws IOException {
        Path from = TEST_PROJECTS.resolve(name);
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (dir.getFileName().toString().equals("target")) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Files.createDirectories(to.resolve(from.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, to.resolve(from.relativize(file)));
                return FileVisitResult.CONTINUE;
            }
        });
        return to;
    }

    /** Everything generation produces: the generated sources, the flattened poms and each module's stored data. */
    private static Map<String, String> snapshot(Path project) throws Exception {
        Map<String, String> files = new TreeMap<>();
        Path qraven = project.resolve("target/qraven");
        for (String dir : List.of("build-src", "bootstrap-src", "flattened-poms")) {
            Path root = qraven.resolve(dir);
            if (Files.isDirectory(root)) {
                try (var walk = Files.walk(root)) {
                    for (Path f : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                        files.put(dir + "/" + root.relativize(f),
                                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                                        .digest(Files.readAllBytes(f))));
                    }
                }
            }
        }
        var state = StateStore.read(qraven.resolve("state.cbor"), null, null, null);
        assertThat(state).as("generation state is written").isPresent();
        for (int i = 0; i < state.get().size(); i++) {
            files.put("state/" + state.get().moduleIds().get(i), StateStore.toJson(state.get().module(i)));
        }
        return files;
    }

    /**
     * Makes {@code file} clearly newer than everything the earlier runs wrote, instead of sleeping to get a
     * distinct modification time.
     */
    private static void markNewer(Path file) throws IOException {
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5000));
    }

    private static void edit(Path pom, String from, String to) throws IOException {
        String text = Files.readString(pom);
        assertThat(text).as("the pom to edit contains %s", from).contains(from);
        Files.writeString(pom, text.replace(from, to));
        markNewer(pom);
    }

    private static final String OPENTEST4J = """
            <dependency>
                <groupId>org.opentest4j</groupId>
                <artifactId>opentest4j</artifactId>
                <version>1.3.0</version>
            </dependency>
            """;

    private static void addDependency(Path pom, String dependency) throws IOException {
        String text = Files.readString(pom);
        if (text.contains("<dependencies>") && !text.contains("<dependencyManagement>")) {
            Files.writeString(pom, text.replaceFirst("<dependencies>", "<dependencies>\n" + dependency));
        } else if (text.contains("</dependencyManagement>")) {
            Files.writeString(pom, text.replace("</dependencyManagement>",
                    "</dependencyManagement>\n<dependencies>\n" + dependency + "</dependencies>"));
        } else {
            Files.writeString(pom, text.replace("</project>", "<dependencies>\n" + dependency + "</dependencies>\n</project>"));
        }
        markNewer(pom);
    }

    /**
     * Generates, edits, regenerates incrementally and checks the result against a full regeneration.
     * Returns the output of the incremental run.
     */
    private static String check(String projectName, Path tmp, Edit edit) throws Exception {
        Path project = copyProject(projectName, tmp.resolve("project"));
        Run first = cli(project);
        assertThat(first.exit()).as(first.output()).isZero();

        // poms are compared with the time build.jar was written: the edits make the poms they touch newer
        edit.apply(project);

        Run incremental = cli(project, "-i");
        assertThat(incremental.exit()).as(incremental.output()).isZero();
        Map<String, String> incrementalResult = snapshot(project);

        Run full = cli(project, "-fg");
        assertThat(full.exit()).as(full.output()).isZero();
        Map<String, String> fullResult = snapshot(project);

        assertThat(incrementalResult).as("incremental generation vs full regeneration").isEqualTo(fullResult);
        return incremental.output();
    }

    // ---------------------------------------------------------------- scenarios where it must stay incremental

    @Test
    void addingADependencyToOneModule_recomputesOnlyThatModule(@TempDir Path tmp) throws Exception {
        String output = check("multi-module", tmp, p -> addDependency(p.resolve("util/pom.xml"), OPENTEST4J));

        assertThat(output).contains("Incremental generation: 1 of 4 modules recomputed (com.test:util)");
    }

    @Test
    void editingAModuleOfASharedArtifactId_recomputesOnlyThatModule(@TempDir Path tmp) throws Exception {
        // two modules are named common (com.test.one and com.test.two): the graph tells them apart
        String output = check("same-artifact-id", tmp, p -> addDependency(p.resolve("two-common/pom.xml"), OPENTEST4J));

        assertThat(output).contains("Incremental generation: 1 of 5 modules recomputed (com.test.two:common)");
    }

    @Test
    void editingTheOtherModuleOfASharedArtifactId_recomputesOnlyThatOne(@TempDir Path tmp) throws Exception {
        String output = check("same-artifact-id", tmp, p -> addDependency(p.resolve("one-common/pom.xml"), OPENTEST4J));

        assertThat(output).contains("Incremental generation: 1 of 5 modules recomputed (com.test.one:common)");
    }

    @Test
    void anIncrementalGenerationReportsItsProgressAndHowLongItTook(@TempDir Path tmp) throws Exception {
        String output = check("multi-module", tmp, p -> addDependency(p.resolve("util/pom.xml"), OPENTEST4J));

        assertThat(output)
                .contains("Recomputing 1/1 (util)")
                .contains("Resolving 1/1 (util)")
                .containsPattern("modules recomputed \\(com\\.test:util\\) in \\d+ms")
                .containsPattern("Resolved dependencies in \\d+ms");
    }

    @Test
    void changingAParentProperty_recomputesTheModulesThatInheritIt(@TempDir Path tmp) throws Exception {
        String output = check("multi-module", tmp, p -> edit(p.resolve("pom.xml"),
                "<maven.compiler.release>17</maven.compiler.release>",
                "<maven.compiler.release>21</maven.compiler.release>"));

        assertThat(output).contains("Incremental generation: 4 of 4 modules recomputed");
    }

    @Test
    void anEditThatChangesNothingGenerated_stillMatches(@TempDir Path tmp) throws Exception {
        String output = check("multi-module", tmp, p -> edit(p.resolve("core/pom.xml"),
                "<name>Multi-Module Core</name>", "<name>Multi-Module Core, renamed</name>"));

        assertThat(output).contains("Incremental generation: 1 of 4 modules recomputed (com.test:core)");
    }

    @Test
    void touchingPomsWithoutChangingThem_recomputesNothingAndSettles(@TempDir Path tmp) throws Exception {
        Path project = copyProject("multi-module", tmp.resolve("project"));
        assertThat(cli(project).exit()).isZero();
        Map<String, String> before = snapshot(project);
        Path util = project.resolve("util/pom.xml");
        Files.writeString(util, Files.readString(util));
        // the pom is newer than build.jar, but not in the future: build.jar written by the next run must be newer
        Files.setLastModifiedTime(project.resolve("target/qraven/build.jar"),
                FileTime.fromMillis(System.currentTimeMillis() - 60_000));
        Files.setLastModifiedTime(util, FileTime.fromMillis(System.currentTimeMillis() - 30_000));

        Run touched = cli(project, "-i");

        assertThat(touched.output()).contains("Incremental generation: 0 of 4 modules recomputed");
        assertThat(snapshot(project)).isEqualTo(before);
        // the generation is recorded as checked, so the next run has nothing to do
        assertThat(cli(project, "-i").output()).contains("Build files up to date");
    }

    @Test
    void anExtensionAndItsDeploymentModule_stayConsistent(@TempDir Path tmp) throws Exception {
        String output = check("fake-quarkus-extension", tmp, p -> edit(p.resolve("runtime/pom.xml"),
                "<provides>com.test.ext.fake</provides>",
                "<provides>com.test.ext.fake</provides><provides>com.test.ext.fake2</provides>"));

        assertThat(output).contains("Incremental generation: 1 of 3 modules recomputed");
    }

    @Test
    void addingADependencyToTheDeploymentModule(@TempDir Path tmp) throws Exception {
        String output = check("fake-quarkus-extension", tmp,
                p -> addDependency(p.resolve("deployment/pom.xml"), OPENTEST4J));

        assertThat(output).contains("Incremental generation: 1 of 3 modules recomputed");
    }

    // ---------------------------------------------------------------- scenarios that must fall back to a full run

    @Test
    void addingAModule_fallsBackToFullGeneration(@TempDir Path tmp) throws Exception {
        String output = check("multi-module", tmp, p -> {
            Path extra = Files.createDirectories(p.resolve("extra"));
            Files.writeString(extra.resolve("pom.xml"), """
                    <project xmlns="http://maven.apache.org/POM/4.0.0">
                      <modelVersion>4.0.0</modelVersion>
                      <parent>
                        <groupId>com.test</groupId>
                        <artifactId>multi-module-parent</artifactId>
                        <version>1.0.0</version>
                      </parent>
                      <artifactId>extra</artifactId>
                    </project>
                    """);
            edit(p.resolve("pom.xml"), "<module>app</module>", "<module>app</module>\n<module>extra</module>");
        });

        assertThat(output).contains("Incremental generation not possible (modules were added or removed)");
    }

    @Test
    void withoutAPreviousState_fallsBackToFullGeneration(@TempDir Path tmp) throws Exception {
        String output = check("multi-module", tmp, p -> {
            Files.delete(p.resolve("target/qraven/state.cbor"));
            addDependency(p.resolve("util/pom.xml"), OPENTEST4J);
        });

        assertThat(output).contains("Incremental generation not possible (no usable previous generation state)");
    }

    @Test
    void aCorruptState_fallsBackToFullGeneration(@TempDir Path tmp) throws Exception {
        String output = check("multi-module", tmp, p -> {
            Path state = p.resolve("target/qraven/state.cbor");
            byte[] bytes = Files.readAllBytes(state);
            bytes[bytes.length / 2] ^= 0x55;
            Files.write(state, bytes);
            addDependency(p.resolve("util/pom.xml"), OPENTEST4J);
        });

        assertThat(output).contains("Incremental generation not possible (no usable previous generation state)");
    }

    @Test
    void aDifferentEnvironment_fallsBackToFullGeneration(@TempDir Path tmp) throws Exception {
        Path project = copyProject("multi-module", tmp.resolve("project"));
        assertThat(cli(project).exit()).isZero();
        addDependency(project.resolve("util/pom.xml"), OPENTEST4J);

        // a -D can change how poms are interpolated and which profiles are active
        Run run = cli(project, List.of("-Dsome.user.property=changed"), "-i");

        assertThat(run.output()).contains("Incremental generation not possible (no usable previous generation state)");
    }

    // ---------------------------------------------------------------- failures

    @Test
    void anUnresolvableDependency_failsLikeAFullGenerationAndRecovers(@TempDir Path tmp) throws Exception {
        Path project = copyProject("multi-module", tmp.resolve("project"));
        assertThat(cli(project).exit()).isZero();
        Path pom = project.resolve("util/pom.xml");
        String original = Files.readString(pom);
        addDependency(pom, """
                <dependency>
                    <groupId>com.test.nonexistent</groupId>
                    <artifactId>missing</artifactId>
                    <version>1.2.3</version>
                </dependency>
                """);

        Run failed = cli(project, "-i");

        assertThat(failed.exit()).as(failed.output()).isNotZero();
        assertThat(failed.output()).contains("com.test.nonexistent:missing:jar:1.2.3");

        // the failed attempt must not leave a state that describes files it did not finish writing
        Files.writeString(pom, original);
        markNewer(pom);
        Run recovered = cli(project, "-i");
        assertThat(recovered.exit()).as(recovered.output()).isZero();
        Map<String, String> incremental = snapshot(project);
        assertThat(cli(project, "-fg").exit()).isZero();
        assertThat(incremental).isEqualTo(snapshot(project));
    }

    // ---------------------------------------------------------------- the flattened poms

    /**
     * The build compares a flattened pom's timestamp with the installed artifact's. Rewriting it with the same
     * content made its module, and everything that depends on it, look changed after every regeneration.
     */
    @Test
    void regeneratingKeepsAnUnchangedFlattenedPomAsItWas(@TempDir Path tmp) throws Exception {
        Path project = copyProject("platform-bom", tmp.resolve("project"));
        assertThat(cli(project).exit()).isZero();
        Path flattened = project.resolve("target/qraven/flattened-poms/com.test/test-bom-1.0.0.pom");
        assertThat(flattened).exists();
        Files.setLastModifiedTime(flattened, FileTime.fromMillis(System.currentTimeMillis() - 10_000));
        var before = Files.getLastModifiedTime(flattened);

        assertThat(cli(project, "-fg").exit()).isZero();

        assertThat(Files.getLastModifiedTime(flattened)).isEqualTo(before);
    }

    @Test
    void aChangedFlattenedPomIsRewritten(@TempDir Path tmp) throws Exception {
        Path project = copyProject("platform-bom", tmp.resolve("project"));
        assertThat(cli(project).exit()).isZero();
        Path flattened = project.resolve("target/qraven/flattened-poms/com.test/test-bom-1.0.0.pom");
        String content = Files.readString(flattened);
        Files.setLastModifiedTime(flattened, FileTime.fromMillis(System.currentTimeMillis() - 10_000));
        var before = Files.getLastModifiedTime(flattened);
        edit(project.resolve("bom/pom.xml"), "<zed.version>2.0</zed.version>", "<zed.version>2.5</zed.version>");

        assertThat(cli(project, "-fg").exit()).isZero();

        assertThat(Files.readString(flattened)).isNotEqualTo(content).contains("2.5");
        assertThat(Files.getLastModifiedTime(flattened)).isGreaterThan(before);
    }

    /** What an older qraven wrote (a flat name) or a module that is gone left behind must not accumulate. */
    private static void plantStaleFlattenedPoms(Path project) throws IOException {
        Path dir = project.resolve("target/qraven/flattened-poms");
        Files.writeString(dir.resolve("test-bom-1.0.0.pom"), "<project/>");
        Files.createDirectories(dir.resolve("org.gone"));
        Files.writeString(dir.resolve("org.gone/gone-1.0.pom"), "<project/>");
    }

    @Test
    void aFullGenerationRemovesStaleFlattenedPoms(@TempDir Path tmp) throws Exception {
        Path project = copyProject("platform-bom", tmp.resolve("project"));
        assertThat(cli(project).exit()).isZero();
        Path flattened = project.resolve("target/qraven/flattened-poms/com.test/test-bom-1.0.0.pom");
        plantStaleFlattenedPoms(project);
        Files.setLastModifiedTime(flattened, FileTime.fromMillis(System.currentTimeMillis() - 10_000));
        var before = Files.getLastModifiedTime(flattened);

        assertThat(cli(project, "-fg").exit()).isZero();

        Path dir = project.resolve("target/qraven/flattened-poms");
        assertThat(dir.resolve("test-bom-1.0.0.pom")).doesNotExist();
        assertThat(dir.resolve("org.gone")).doesNotExist();
        assertThat(flattened).exists();
        assertThat(Files.getLastModifiedTime(flattened)).isEqualTo(before);
    }

    @Test
    void anIncrementalGenerationRemovesStaleFlattenedPomsToo(@TempDir Path tmp) throws Exception {
        Path project = copyProject("platform-bom", tmp.resolve("project"));
        assertThat(cli(project).exit()).isZero();
        plantStaleFlattenedPoms(project);
        edit(project.resolve("bom/pom.xml"), "<zed.version>2.0</zed.version>", "<zed.version>2.5</zed.version>");

        assertThat(cli(project, "-i").output()).contains("Incremental generation:");

        Path dir = project.resolve("target/qraven/flattened-poms");
        assertThat(dir.resolve("test-bom-1.0.0.pom")).doesNotExist();
        assertThat(dir.resolve("org.gone")).doesNotExist();
        assertThat(dir.resolve("com.test/test-bom-1.0.0.pom")).exists();
    }

    // ---------------------------------------------------------------- removing a module

    private static List<String> jarEntries(Path jar) throws IOException {
        try (var zip = new java.util.zip.ZipFile(jar.toFile())) {
            return zip.stream().map(e -> e.getName()).toList();
        }
    }

    /**
     * A removed module must leave nothing behind: not in the state the build reads its modules from, not in the
     * main class that lists them, and no class of its own in the jar.
     */
    private static void assertNothingLeftOf(Path project, String module) throws IOException {
        Path qraven = project.resolve("target/qraven");
        assertThat(GeneratedModules.ids(qraven)).noneMatch(id -> id.endsWith(":" + module));
        assertThat(Files.readString(qraven.resolve("build-src/Build.java"))).doesNotContain(":" + module);
        assertThat(jarEntries(qraven.resolve("build.jar"))).noneMatch(e -> e.startsWith("Build_"));
        try (var files = Files.list(qraven.resolve("build-src"))) {
            assertThat(files.map(f -> f.getFileName().toString())).noneMatch(n -> n.startsWith("Build_"));
        }
    }

    @Test
    void removingAModuleFromTheBuild_leavesNothingOfIt(@TempDir Path tmp) throws Exception {
        Path project = copyProject("multi-module", tmp.resolve("project"));
        assertThat(cli(project).exit()).isZero();
        assertThat(GeneratedModules.ids(project.resolve("target/qraven"))).contains("com.test:app");
        // the module's directory stays, it is just no longer part of the build
        edit(project.resolve("pom.xml"), "<module>app</module>", "");

        Run incremental = cli(project, "-i");

        assertThat(incremental.exit()).as(incremental.output()).isZero();
        assertThat(incremental.output())
                .contains("Incremental generation not possible (modules were added or removed)");
        assertNothingLeftOf(project, "app");
        Map<String, String> result = snapshot(project);
        assertThat(cli(project, "-fg").exit()).isZero();
        assertThat(result).isEqualTo(snapshot(project));
    }

    @Test
    void deletingAModulesDirectory_leavesNothingOfIt(@TempDir Path tmp) throws Exception {
        Path project = copyProject("multi-module", tmp.resolve("project"));
        assertThat(cli(project).exit()).isZero();
        edit(project.resolve("pom.xml"), "<module>app</module>", "");
        try (var walk = Files.walk(project.resolve("app"))) {
            for (Path p : (Iterable<Path>) walk.sorted(java.util.Comparator.reverseOrder())::iterator) {
                Files.delete(p);
            }
        }

        Run incremental = cli(project, "-i");

        assertThat(incremental.exit()).as(incremental.output()).isZero();
        assertThat(incremental.output()).contains("modules were added or removed");
        assertNothingLeftOf(project, "app");
    }

    @Test
    void aRemovedModuleDoesNotComeBackIntoTheBuildJar(@TempDir Path tmp) throws Exception {
        // the same, but through a real build, as the stale class used to be linked into build.jar
        Path project = copyProject("multi-module", tmp.resolve("project"));
        Run first = cli(project, "+build", "-i");
        assertThat(first.exit()).as(first.output()).isZero();
        edit(project.resolve("pom.xml"), "<module>app</module>", "");

        Run build = cli(project, "+build", "-i");
        assertThat(build.exit()).as(build.output()).isZero();
        assertThat(build.output()).contains("3 succeeded");

        assertNothingLeftOf(project, "app");
    }
}
