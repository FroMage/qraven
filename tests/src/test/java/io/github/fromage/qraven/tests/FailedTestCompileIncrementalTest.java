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
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** With test ordering, a failed test compilation must not make the next incremental run skip the module. */
class FailedTestCompileIncrementalTest {

    static final Path PROJECTS = Path.of(System.getProperty("user.dir")).getParent().resolve("test-projects");

    private static Path copyFixture(Path into, String name) throws IOException {
        Path fixture = PROJECTS.resolve(name);
        Path project = into.resolve(name);
        try (Stream<Path> paths = Files.walk(fixture)) {
            for (Path source : paths.filter(p -> !p.toString().contains("/target")).toList()) {
                Path target = project.resolve(fixture.relativize(source).toString());
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(source, target);
                }
            }
        }
        return project;
    }

    private record Result(int exit, String output) {
    }

    private static Result run(Path buildJar, Path project, String... args) throws Exception {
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
        return new Result(process.waitFor(), output);
    }

    @Test
    void failedTestCompileIsNotHiddenOnNextRun(@TempDir Path tmp) throws Exception {
        Path project = copyFixture(tmp, "test-compilation");
        DependencyResolver resolver = new DependencyResolver();
        List<ModuleInfo> modules = new PomParser(project, resolver).parseProject();
        Path outputDir = tmp.resolve("out");
        BuildFileGenerator generator = new BuildFileGenerator(project, outputDir, 1, resolver);
        generator.generate(modules);
        generator.compileAndPackage();
        Path buildJar = outputDir.resolve("build.jar");

        Result first = run(buildJar, project, "-i");
        assertThat(first.exit()).as(first.output()).isEqualTo(0);

        Path test = project.resolve("lib/src/test/java/com/test/lib/LibTest.java");
        Files.writeString(test, Files.readString(test).replace("Lib.add(1, 2)", "Lib.doesNotExist(1, 2)"));

        Result second = run(buildJar, project, "-i");
        assertThat(second.exit()).as(second.output()).isNotEqualTo(0);

        // nothing changed since the failure: it must fail again, not be reported as up to date
        Result third = run(buildJar, project, "-i");
        assertThat(third.exit()).as(third.output()).isNotEqualTo(0);
    }
}
