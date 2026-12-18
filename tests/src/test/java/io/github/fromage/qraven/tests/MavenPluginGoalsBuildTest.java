package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.BuildFileGenerator;
import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.PomParser;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Plugin goals whose results end up in the artifacts: module-services-plugin:generate,
 * maven-resources-plugin:copy-resources and maven-jar-plugin:test-jar.
 */
class MavenPluginGoalsBuildTest {

    @AfterAll
    static void removeInstalledArtifacts() throws Exception {
        TestRepo.removeInstalled("plugin-goals");
    }

    @Test
    void servicesCopiedResourcesAndTestsJar(@TempDir Path tmp) throws Exception {
        Path project = Files.createDirectories(tmp.resolve("project"));
        Files.writeString(project.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.test</groupId>
                    <artifactId>plugin-goals</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <maven.compiler.release>17</maven.compiler.release>
                        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                        <greeting>hello</greeting>
                    </properties>
                    <build>
                        <plugins>
                            <plugin>
                                <groupId>io.github.dmlloyd.maven</groupId>
                                <artifactId>module-services-plugin</artifactId>
                                <version>1.3</version>
                                <executions>
                                    <execution><id>generate-services</id><goals><goal>generate</goal></goals></execution>
                                </executions>
                            </plugin>
                            <plugin>
                                <artifactId>maven-resources-plugin</artifactId>
                                <executions>
                                    <execution>
                                        <id>copy-extra</id>
                                        <phase>generate-sources</phase>
                                        <goals><goal>copy-resources</goal></goals>
                                        <configuration>
                                            <outputDirectory>${project.build.outputDirectory}/extra/</outputDirectory>
                                            <resources>
                                                <resource>
                                                    <directory>${project.basedir}/extra-files</directory>
                                                    <includes><include>keep.txt</include><include>filtered.txt</include></includes>
                                                </resource>
                                            </resources>
                                        </configuration>
                                    </execution>
                                </executions>
                            </plugin>
                            <plugin>
                                <artifactId>maven-jar-plugin</artifactId>
                                <executions>
                                    <execution><goals><goal>test-jar</goal></goals></execution>
                                </executions>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """);
        Path pkg = Files.createDirectories(project.resolve("src/main/java/com/test"));
        Files.writeString(pkg.resolve("Task.java"), "package com.test;\npublic class Task implements Runnable { public void run() {} }\n");
        Files.writeString(project.resolve("src/main/java/module-info.java"),
                "module com.test.goals { provides java.lang.Runnable with com.test.Task; }\n");
        Path testPkg = Files.createDirectories(project.resolve("src/test/java/com/test"));
        Files.writeString(testPkg.resolve("Helper.java"), "package com.test;\npublic class Helper {}\n");
        Path extra = Files.createDirectories(project.resolve("extra-files"));
        Files.writeString(extra.resolve("keep.txt"), "kept\n");
        Files.writeString(extra.resolve("skipped.txt"), "skipped\n");
        Files.writeString(extra.resolve("filtered.txt"), "${greeting}\n");

        DependencyResolver resolver = new DependencyResolver();
        List<ModuleInfo> modules = new PomParser(project, resolver).parseProject();
        Path outputDir = tmp.resolve("out");
        BuildFileGenerator generator = new BuildFileGenerator(project, outputDir, 1, resolver);
        generator.generate(modules);
        generator.compileAndPackage();
        run(outputDir.resolve("build.jar"), project);

        try (JarFile jar = new JarFile(project.resolve("target/plugin-goals-1.0.0.jar").toFile())) {
            assertThat(new String(jar.getInputStream(jar.getEntry("META-INF/services/java.lang.Runnable")).readAllBytes(),
                    StandardCharsets.UTF_8)).endsWith("\ncom.test.Task\n").startsWith("# NOTE: this file was generated");
            // module-info.java was compiled, with the module version
            var descriptor = java.lang.module.ModuleDescriptor.read(
                    jar.getInputStream(jar.getEntry("module-info.class")));
            assertThat(descriptor.name()).isEqualTo("com.test.goals");
            assertThat(descriptor.rawVersion()).contains("1.0.0");
            assertThat(jar.getEntry("extra/keep.txt")).isNotNull();
            assertThat(jar.getEntry("extra/skipped.txt")).isNull();
            // not filtered: filtering is off for the resource
            assertThat(new String(jar.getInputStream(jar.getEntry("extra/filtered.txt")).readAllBytes(),
                    StandardCharsets.UTF_8)).isEqualTo("${greeting}\n");
        }
        Path tests = Path.of(System.getProperty("user.home"),
                ".m2/repository/com/test/plugin-goals/1.0.0/plugin-goals-1.0.0-tests.jar");
        assertThat(tests).exists();
        try (JarFile jar = new JarFile(tests.toFile())) {
            assertThat(jar.getEntry("com/test/Helper.class")).isNotNull();
        }
    }

    private static String run(Path buildJar, Path project) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElse("java"), TestEnv.HOME_ARG,
                "-jar", buildJar.toString(), "-Dno-progress"));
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
}
