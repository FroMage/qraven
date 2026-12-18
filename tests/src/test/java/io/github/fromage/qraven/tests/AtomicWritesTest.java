package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.QravenCli;
import io.github.fromage.qraven.hardcoded.runtime.BuildRuntime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Generated artifacts and state that later steps trust by presence and mtime must never be left half written. */
class AtomicWritesTest {

    static final Path TEST_PROJECTS = Path.of(System.getProperty("user.dir")).getParent().resolve("test-projects");

    private record Run(int exit, String output) {
    }

    /** Runs qraven in its own JVM, since it exits the process when generation fails. */
    private static Run qraven(Path project, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), TestEnv.HOME_ARG,
                "-cp", System.getProperty("java.class.path"), QravenCli.class.getName(),
                "-p", project.toString(), "-nb", "-Dno-progress"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Run(p.waitFor(), out);
    }

    private static Path copyProject(Path to) throws IOException {
        Path from = TEST_PROJECTS.resolve("simple-jar");
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : (Iterable<Path>) walk.filter(f -> !f.toString().contains("/target"))::iterator) {
                Path target = to.resolve(from.relativize(p));
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(p, target);
                }
            }
        }
        return to;
    }

    @Test
    void install_failedCopyKeepsThePreviouslyInstalledJar(@TempDir Path tmp) throws Exception {
        Path source = tmp.resolve("new.jar");
        Files.writeString(source, "new");
        Path pom = TEST_PROJECTS.resolve("simple-jar/pom.xml");
        Path home = tmp.resolve("home");
        Path dir = home.resolve(".m2/repository/com/test/atomic/1.0");
        Files.createDirectories(dir);
        Path installed = dir.resolve("atomic-1.0.jar");
        Files.writeString(installed, "old");
        // the copy fails once it gets to the source
        Files.setPosixFilePermissions(source, PosixFilePermissions.fromString("---------"));
        assumeTrue(!Files.isReadable(source), "running as a user that ignores file permissions");

        String originalHome = System.getProperty("user.home");
        BuildRuntime runtime = new BuildRuntime(TEST_PROJECTS);
        try {
            System.setProperty("user.home", home.toString());
            assertThatThrownBy(() -> runtime.install(source, pom, "com.test", "atomic", "1.0", "jar"))
                    .isInstanceOf(RuntimeException.class);
        } finally {
            System.setProperty("user.home", originalHome);
            runtime.close();
        }
        assertThat(installed).hasContent("old");
        try (Stream<Path> files = Files.list(dir)) {
            assertThat(files.map(f -> f.getFileName().toString())).noneMatch(n -> n.endsWith(".tmp"));
        }
    }

    @Test
    void generation_failingToWriteTheStateFails(@TempDir Path tmp) throws Exception {
        Path project = copyProject(tmp.resolve("project"));
        // a non-empty directory where the state file goes: the state cannot be written
        Path state = project.resolve("target/qraven/state.cbor");
        Files.createDirectories(state);
        Files.writeString(state.resolve("blocker"), "x");

        Run run = qraven(project, "-fg");

        assertThat(run.exit()).as(run.output()).isNotZero();
        assertThat(project.resolve("target/qraven/generation.complete")).doesNotExist();
    }

    @Test
    void regeneratesWhenThePreviousGenerationDidNotComplete(@TempDir Path tmp) throws Exception {
        Path project = copyProject(tmp.resolve("project"));
        Run first = qraven(project);
        assertThat(first.exit()).as(first.output()).isZero();
        Path marker = project.resolve("target/qraven/generation.complete");
        assertThat(marker).exists();

        Run unchanged = qraven(project);
        assertThat(unchanged.output()).doesNotContain("Regenerating");

        // as left by a generation that failed after it started, with the poms older than build.jar
        Files.delete(marker);
        Run run = qraven(project);
        assertThat(run.exit()).as(run.output()).isZero();
        assertThat(run.output()).contains("Regenerating: the previous generation did not complete");
        assertThat(marker).exists();
    }
}
