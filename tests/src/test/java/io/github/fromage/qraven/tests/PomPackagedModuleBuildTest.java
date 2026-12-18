package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.BuildFileGenerator;
import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.PomParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A pom-packaged module that is ordered after another reactor module (here its parent) has no main
 * classpath to hand to test compilation: it must still build, not fail with a NullPointerException.
 */
class PomPackagedModuleBuildTest {

    static final Path FIXTURE = Path.of(System.getProperty("user.dir"))
            .getParent().resolve("test-projects/pom-packaged-module");

    private static Path copyFixture(Path into) throws IOException {
        Path project = into.resolve("pom-packaged-module");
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

    @Test
    void buildsAPomModuleThatHasBuildOrderDependencies(@TempDir Path tmp) throws Exception {
        Path project = copyFixture(tmp);
        Path outputDir = tmp.resolve("out");

        DependencyResolver resolver = new DependencyResolver();
        List<ModuleInfo> modules = new PomParser(project, resolver).parseProject();
        BuildFileGenerator generator = new BuildFileGenerator(project, outputDir, 1, resolver);
        generator.generate(modules);
        generator.compileAndPackage();

        ProcessBuilder pb = new ProcessBuilder(
                ProcessHandle.current().info().command().orElse("java"), TestEnv.HOME_ARG,
                "-jar", outputDir.resolve("build.jar").toString(), "-Dno-progress");
        pb.directory(project.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            output = reader.lines().collect(Collectors.joining("\n"));
        }
        assertThat(process.waitFor()).as(output).isEqualTo(0);
        assertThat(output).doesNotContain("NullPointerException");
    }
}
