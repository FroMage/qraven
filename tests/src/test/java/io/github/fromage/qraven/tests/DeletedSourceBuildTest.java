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
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** An incremental build must not keep the classes of sources that were deleted since the last build. */
class DeletedSourceBuildTest {

    static final Path FIXTURE = Path.of(System.getProperty("user.dir"))
            .getParent().resolve("test-projects/simple-jar");

    private static Path copyFixture(Path into) throws IOException {
        Path project = into.resolve("simple-jar");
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
        List<String> cmd = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElse("java"),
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

    @Test
    void deletedSourceLeavesNoClassBehind(@TempDir Path tmp) throws Exception {
        Path project = copyFixture(tmp);
        Path extra = project.resolve("src/main/java/com/test/Extra.java");
        Files.writeString(extra, "package com.test;\npublic class Extra {}\n");

        DependencyResolver resolver = new DependencyResolver();
        List<ModuleInfo> modules = new PomParser(project, resolver).parseProject();
        Path outputDir = tmp.resolve("out");
        BuildFileGenerator generator = new BuildFileGenerator(project, outputDir, 1, resolver);
        generator.generate(modules);
        generator.compileAndPackage();
        Path buildJar = outputDir.resolve("build.jar");

        run(buildJar, project);
        Path extraClass = project.resolve("target/classes/com/test/Extra.class");
        assertThat(extraClass).exists();

        Files.delete(extra);
        // make sure the change is seen whatever the timestamp granularity
        Files.setLastModifiedTime(project.resolve("src/main/java/com/test"),
                FileTime.fromMillis(System.currentTimeMillis() + 5000));
        run(buildJar, project, "-i");

        assertThat(extraClass).doesNotExist();
        try (JarFile jar = new JarFile(project.resolve("target/simple-jar-1.0.0.jar").toFile())) {
            assertThat(jar.getEntry("com/test/Extra.class")).isNull();
            assertThat(jar.getEntry("com/test/Hello.class")).isNotNull();
        }
    }
}
