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

/** quarkus-platform-bom-maven-plugin:generate-platform-descriptor, from the pom to the installed JSON. */
class PlatformDescriptorBuildTest {

    static final Path FIXTURE = Path.of(System.getProperty("user.dir"))
            .getParent().resolve("test-projects/platform-descriptor");

    static final Path INSTALLED = Path.of(System.getProperty("user.home"),
            ".m2/repository/com/test/desc/test-bom-quarkus-platform-descriptor/1.0.0");
    static final Path INSTALLED_JSON = INSTALLED.resolve("test-bom-quarkus-platform-descriptor-1.0.0-1.0.0.json");

    private record BuildResult(int exitCode, String output) {}

    private static Path copyFixture(Path into) throws IOException {
        Path project = into.resolve("platform-descriptor");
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

    private static void generate(Path projectDir, Path outputDir) throws IOException {
        DependencyResolver resolver = new DependencyResolver();
        List<ModuleInfo> modules = new PomParser(projectDir, resolver).parseProject();
        BuildFileGenerator generator = new BuildFileGenerator(projectDir, outputDir, 1, resolver);
        generator.generate(modules);
        generator.compileAndPackage();
    }

    private static BuildResult runBuild(Path outputDir, Path projectDir, String... extraArgs) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(ProcessHandle.current().info().command().orElse("java"));
        cmd.add(TestEnv.HOME_ARG);
        cmd.add("-jar");
        cmd.add(outputDir.resolve("build.jar").toString());
        cmd.add("-Dno-progress");
        cmd.addAll(List.of(extraArgs));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(projectDir.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            output = reader.lines().collect(Collectors.joining("\n"));
        }
        return new BuildResult(process.waitFor(), output);
    }

    @Test
    void generationCarriesTheGoalConfiguration(@TempDir Path tmp) throws Exception {
        Path project = copyFixture(tmp);
        Path outputDir = tmp.resolve("out");
        generate(project, outputDir);

        var descriptor = GeneratedModules.module(outputDir, "test-bom-quarkus-platform-descriptor");
        assertThat(descriptor.platformDescriptor())
                .containsEntry("bomArtifactId", "test-bom")
                .containsEntry("processGroupIds", "com.test.desc")
                .containsEntry("quarkusCoreVersion", "3.0.0");
        assertThat(GeneratedModules.module(outputDir, "ext-a").platformDescriptor()).isEmpty();
        // the extensions' jars and the BOM are what the descriptor is made of, so they are built first
        assertThat(descriptor.buildOrderModuleDependencyIds()).contains("com.test.desc:ext-a", "com.test.desc:ext-b", "com.test.desc:test-bom");
    }

    @Test
    void installsThePlatformDescriptor(@TempDir Path tmp) throws Exception {
        Path project = copyFixture(tmp);
        Path outputDir = tmp.resolve("out");
        generate(project, outputDir);
        Files.deleteIfExists(INSTALLED_JSON);

        BuildResult result = runBuild(outputDir, project);
        assertThat(result.exitCode()).as(result.output()).isEqualTo(0);

        assertThat(INSTALLED_JSON).exists();
        String json = Files.readString(INSTALLED_JSON);
        assertThat(json)
                .contains("com.test.desc:test-bom-quarkus-platform-descriptor:1.0.0:json:1.0.0")
                .contains("\"quarkus-core-version\" : \"3.0.0\"")
                .contains("com.test.desc:ext-a::jar:1.0.0")
                .contains("Ext A, overridden")
                .contains("https://example.com/guide")
                .contains("\"keywords\"")
                .doesNotContain("\"labels\"")
                .doesNotContain("ext-b::jar")
                .doesNotContain("deployment");
        assertThat(Files.exists(project.resolve(
                "descriptor/target/test-bom-quarkus-platform-descriptor-1.0.0-1.0.0.json"))).isTrue();
    }

    @Test
    void anIncrementalBuildInstallsAMissingDescriptor(@TempDir Path tmp) throws Exception {
        Path project = copyFixture(tmp);
        Path outputDir = tmp.resolve("out");
        generate(project, outputDir);
        assertThat(runBuild(outputDir, project).exitCode()).isEqualTo(0);

        Files.delete(INSTALLED_JSON);
        BuildResult result = runBuild(outputDir, project, "--incremental");
        assertThat(result.exitCode()).as(result.output()).isEqualTo(0);
        assertThat(INSTALLED_JSON).as(result.output()).exists();
    }
}
