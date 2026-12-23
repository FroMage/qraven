package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.LocalRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code -Dmaven.repo.local=<dir>} (issue #51): the whole build, from the real CLI in its own JVM, reads from and
 * installs to that repository, and writes nothing to {@code ~/.m2}.
 */
class LocalRepositoryBuildTest {

    private static final Path TEST_PROJECTS = EndToEndBuildTest.TEST_PROJECTS;
    private static final Path REAL_M2 = Path.of(System.getProperty("user.home"), ".m2", "repository");

    @Test
    void defaultIsTheM2Repository() {
        assertThat(LocalRepository.compute(null, "/home/u")).isEqualTo(Path.of("/home/u/.m2/repository"));
        assertThat(LocalRepository.compute("  ", "/home/u")).isEqualTo(Path.of("/home/u/.m2/repository"));
    }

    @Test
    void theFlagIsAbsoluteNormalizedAndExpandsTheTilde() {
        assertThat(LocalRepository.compute("/opt/repo/", "/home/u")).isEqualTo(Path.of("/opt/repo"));
        assertThat(LocalRepository.compute("/opt/a/../repo", "/home/u")).isEqualTo(Path.of("/opt/repo"));
        assertThat(LocalRepository.compute("~/repo", "/home/u")).isEqualTo(Path.of("/home/u/repo"));
        assertThat(LocalRepository.compute("~", "/home/u")).isEqualTo(Path.of("/home/u"));
        assertThat(LocalRepository.compute("rel/repo", "/home/u")).isAbsolute()
                .isEqualTo(Path.of("rel/repo").toAbsolutePath());
    }

    @Test
    void pathsInTheRepositoryAreTokenizedAndResolveBack() {
        String old = System.getProperty(LocalRepository.PROPERTY);
        System.setProperty(LocalRepository.PROPERTY, "/opt/repo");
        try {
            assertThat(LocalRepository.path()).isEqualTo(Path.of("/opt/repo"));
            assertThat(LocalRepository.portable("/opt/repo/a/b/1/b-1.jar")).isEqualTo("$M2/a/b/1/b-1.jar");
            assertThat(LocalRepository.portable("/opt/repository2/a.jar")).isEqualTo("/opt/repository2/a.jar");
            assertThat(LocalRepository.resolve("$M2/a/b/1/b-1.jar")).isEqualTo("/opt/repo/a/b/1/b-1.jar");
            assertThat(LocalRepository.resolve("/elsewhere/x.jar")).isEqualTo("/elsewhere/x.jar");
        } finally {
            if (old == null) {
                System.clearProperty(LocalRepository.PROPERTY);
            } else {
                System.setProperty(LocalRepository.PROPERTY, old);
            }
        }
    }

    @Test
    void buildInstallsToTheConfiguredRepositoryAndNothingElsewhere(@TempDir Path tmp) throws Exception {
        Path seed = seedRepository(tmp.resolve("seed"));
        Path repo1 = copyTree(seed, tmp.resolve("repo1"), true);
        Path repo2 = copyTree(seed, tmp.resolve("repo2"), true);
        Path project = copyTree(TEST_PROJECTS.resolve("custom-local-repo"), tmp.resolve("project"), false);
        Path log = tmp.resolve("build.log");

        TreeMap<String, String> before = snapshotM2();

        // 1. a first build with the flag
        int exit = qraven(project, log, "-Dmaven.repo.local=" + repo1);
        String out = Files.readString(log);
        assertThat(exit).as(out).isEqualTo(0);
        // (the generation, which resolves, is where the remote repositories would be used)
        assertThat(out).as("the build must not go to a remote repository").contains("Remote transfers: 0 initiated");

        for (String artifact : List.of("custom-repo-lib/1.0.0/custom-repo-lib-1.0.0.jar",
                "custom-repo-lib/1.0.0/custom-repo-lib-1.0.0.pom",
                "custom-repo-app/1.0.0/custom-repo-app-1.0.0.jar",
                "custom-repo-app/1.0.0/custom-repo-app-1.0.0.pom",
                "custom-repo-parent/1.0.0/custom-repo-parent-1.0.0.pom")) {
            assertThat(repo1.resolve("com/test/customrepo").resolve(artifact)).as(artifact).isRegularFile();
        }

        // the banned-dependency check reads the classpath entries, which are in the configured repository
        assertThat(Files.readString(project.resolve("target/qraven/build.log")))
                .contains("[custom-repo-lib] banned dependency: org.apache.commons:commons-lang3")
                .contains("[custom-repo-app] banned dependency: org.apache.commons:commons-lang3");

        // the generated build.jar gets qraven-runtime from the configured repository
        try (JarFile jar = new JarFile(project.resolve("target/qraven/build.jar").toFile())) {
            String classPath = jar.getManifest().getMainAttributes().getValue("Class-Path");
            assertThat(classPath).contains(repo1.toUri().toString())
                    .doesNotContain(REAL_M2.toUri().toString());
        }

        // 2. the same flag again: nothing is generated again
        exit = qraven(project, log, "-Dmaven.repo.local=" + repo1);
        out = Files.readString(log);
        assertThat(exit).as(out).isEqualTo(0);
        assertThat(out).doesNotContain("Regenerating");

        // 3. another repository: a different generation environment, so the generation is redone with it
        exit = qraven(project, log, "-Dmaven.repo.local=" + repo2);
        out = Files.readString(log);
        assertThat(exit).as(out).isEqualTo(0);
        // (the generation, which resolves, is where the remote repositories would be used)
        assertThat(out).as("the build must not go to a remote repository").contains("Remote transfers: 0 initiated");
        assertThat(out).contains("Regenerating: the system properties or JDK changed");
        assertThat(repo2.resolve("com/test/customrepo/custom-repo-app/1.0.0/custom-repo-app-1.0.0.jar"))
                .isRegularFile();
        try (JarFile jar = new JarFile(project.resolve("target/qraven/build.jar").toFile())) {
            String classPath = jar.getManifest().getMainAttributes().getValue("Class-Path");
            assertThat(classPath).contains(repo2.toUri().toString()).doesNotContain(repo1.toUri().toString());
        }

        // nothing of this build went to ~/.m2 (the other tests install under com/test and the runtime under
        // io/github/fromage/qraven, which is not this test's business)
        assertThat(REAL_M2.resolve("com/test/customrepo")).doesNotExist();
        assertThat(snapshotM2()).isEqualTo(before);
    }

    // --- the process ---

    private static int qraven(Path projectDir, Path log, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(ProcessHandle.current().info().command().orElse("java"));
        cmd.add(TestEnv.HOME_ARG);
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add("io.github.fromage.qraven.hardcoded.QravenCli");
        cmd.add("-Dno-progress");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(projectDir.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        return p.waitFor();
    }

    // --- ~/.m2 ---

    /** What the build must leave alone: every file of the real repository but the ones other tests install. */
    private static TreeMap<String, String> snapshotM2() throws IOException {
        TreeMap<String, String> files = new TreeMap<>();
        if (!Files.isDirectory(REAL_M2)) {
            return files;
        }
        try (Stream<Path> walk = Files.walk(REAL_M2)) {
            for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                String rel = REAL_M2.relativize(p).toString();
                if (rel.startsWith("com/test/") || rel.startsWith("io/github/fromage/qraven/")) {
                    continue;
                }
                files.put(rel, Files.getLastModifiedTime(p).toMillis() + ":" + Files.size(p));
            }
        }
        return files;
    }

    // --- a repository holding what the build needs, so that it does not depend on the network ---

    /**
     * What the build resolves (qraven-runtime and its dependency graph as the build computes it, the plugins of the
     * test project and their dependencies) is what the test JVM's private repository holds: it is a mirror of the
     * repository Maven runs the tests with. A graph recomputed here with another resolver differs from the build's
     * (versions, scopes), and whatever the seed misses is downloaded from Maven Central, which made this test depend
     * on the network (and fail on a 429). {@code com/test}, where the other tests install, is left out.
     */
    private static Path seedRepository(Path seed) throws IOException {
        return copyTree(REAL_M2, seed, true, REAL_M2.resolve("com/test"));
    }

    /** A copy of a directory, with hard links for the files when asked to (they are not written to). */
    private static Path copyTree(Path from, Path to, boolean link, Path... excluded) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : (Iterable<Path>) walk.filter(f -> Stream.of(excluded).noneMatch(f::startsWith))
                    .sorted(Comparator.naturalOrder())::iterator) {
                Path dest = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(dest);
                } else if (link) {
                    try {
                        Files.createLink(dest, p);
                    } catch (IOException | UnsupportedOperationException e) {
                        Files.copy(p, dest);
                    }
                } else {
                    Files.copy(p, dest);
                }
            }
        }
        return to;
    }
}
