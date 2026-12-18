package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.BuildFileGenerator;
import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.PomParser;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An extra maven-jar-plugin:jar execution with a classifier attaches a jar: it must be built, installed, and
 * rebuilt when the files it packages change.
 */
class ClassifierJarBuildTest {

    @AfterAll
    static void removeInstalledArtifacts() throws IOException {
        TestRepo.removeInstalled("classifier");
    }

    static final Path FIXTURE = Path.of(System.getProperty("user.dir"))
            .getParent().resolve("test-projects/classifier-jar");

    private static final Path INSTALLED = Path.of(System.getProperty("user.home"),
            ".m2/repository/com/test/classifier/classifier-jar/1.0.0/classifier-jar-1.0.0-codestarts.jar");

    private static Path copyFixture(Path into) throws IOException {
        Path project = into.resolve("classifier-jar");
        try (Stream<Path> paths = Files.walk(FIXTURE)) {
            for (Path source : paths.filter(p -> !p.toString().contains("/target")).toList()) {
                Path target = project.resolve(FIXTURE.relativize(source).toString());
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(source, target);
                }
            }
        }
        return project;
    }

    private static String run(Path buildJar, Path project, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElse("java"), TestEnv.HOME_ARG,
                "-jar", buildJar.toString(), "-Dno-progress"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(project.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            output = reader.lines().collect(Collectors.joining("\n"));
        }
        assertThat(process.waitFor()).as(output).isEqualTo(0);
        return output;
    }

    private static List<String> entries(Path jar) throws IOException {
        try (JarFile jf = new JarFile(jar.toFile())) {
            return jf.stream().map(e -> e.getName()).filter(n -> !n.endsWith("/")).toList();
        }
    }

    @Test
    void buildsInstallsAndTracksTheClassifierJar(@TempDir Path tmp) throws Exception {
        Path project = copyFixture(tmp);
        Path outputDir = tmp.resolve("out");
        Files.deleteIfExists(INSTALLED);

        DependencyResolver resolver = new DependencyResolver();
        List<ModuleInfo> modules = new PomParser(project, resolver).parseProject();
        assertThat(modules.get(0).getJarExecutions()).hasSize(1);
        BuildFileGenerator generator = new BuildFileGenerator(project, outputDir, 1, resolver);
        generator.generate(modules);
        generator.compileAndPackage();
        Path buildJar = outputDir.resolve("build.jar");

        run(buildJar, project);
        Path built = project.resolve("target/classifier-jar-1.0.0-codestarts.jar");
        assertThat(entries(built)).contains("codestarts/java/codestart.yml").noneMatch(n -> n.endsWith(".java"));
        assertThat(INSTALLED).exists();

        assertThat(run(buildJar, project, "-i")).contains("up-to-date").doesNotContain("1 to rebuild");

        // a file that only the classifier jar packages
        Path codestart = project.resolve("src/main/codestarts/java/codestart.yml");
        Files.writeString(codestart, "changed");
        Files.setLastModifiedTime(codestart, FileTime.fromMillis(System.currentTimeMillis() + 5000));
        assertThat(run(buildJar, project, "-i")).contains("1 to rebuild");
        try (JarFile jf = new JarFile(INSTALLED.toFile())) {
            assertThat(new String(jf.getInputStream(jf.getEntry("codestarts/java/codestart.yml")).readAllBytes()))
                    .isEqualTo("changed");
        }
    }
}
