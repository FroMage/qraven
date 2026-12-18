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

/** The plugin.xml of a module with the maven-plugin packaging, from the pom to the jar. */
class MavenPluginPackagingBuildTest {

    @AfterAll
    static void removeInstalledArtifacts() throws Exception {
        TestRepo.removeInstalled("plugin-packaging");
        TestRepo.restorePluginApi();
    }

    @Test
    void descriptorOfAMavenPlugin(@TempDir Path tmp) throws Exception {
        // stand-ins for the plugin API in the private repository: no download from Maven Central at test time
        TestRepo.installPluginApiStubs(tmp);
        Path project = Files.createDirectories(tmp.resolve("project"));
        Files.writeString(project.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.test</groupId>
                    <artifactId>plugin-packaging</artifactId>
                    <version>1.0.0</version>
                    <packaging>maven-plugin</packaging>
                    <prerequisites><maven>3.6.3</maven></prerequisites>
                    <properties>
                        <maven.compiler.release>17</maven.compiler.release>
                        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.apache.maven</groupId>
                            <artifactId>maven-plugin-api</artifactId>
                            <version>3.9.6</version>
                            <scope>provided</scope>
                        </dependency>
                        <dependency>
                            <groupId>org.apache.maven.plugin-tools</groupId>
                            <artifactId>maven-plugin-annotations</artifactId>
                            <version>3.8.1</version>
                            <scope>provided</scope>
                        </dependency>
                    </dependencies>
                </project>
                """);
        Path pkg = Files.createDirectories(project.resolve("src/main/java/com/test"));
        Files.writeString(pkg.resolve("GoMojo.java"), """
                package com.test;
                import org.apache.maven.plugin.AbstractMojo;
                import org.apache.maven.plugins.annotations.Mojo;
                import org.apache.maven.plugins.annotations.Parameter;
                @Mojo(name = "go")
                public class GoMojo extends AbstractMojo {
                    @Parameter(property = "go.names") String[] names;
                    @Parameter String bare;
                    @Deprecated @Parameter(property = "go.old") String old;
                    public void execute() {}
                }
                """);

        DependencyResolver resolver = new DependencyResolver();
        List<ModuleInfo> modules = new PomParser(project, resolver).parseProject();
        assertThat(modules.get(0).getProjectMavenPrerequisite()).isEqualTo("3.6.3");
        Path outputDir = tmp.resolve("out");
        BuildFileGenerator generator = new BuildFileGenerator(project, outputDir, 1, resolver);
        generator.generate(modules);
        generator.compileAndPackage();
        run(outputDir.resolve("build.jar"), project);

        String xml;
        try (JarFile jar = new JarFile(project.resolve("target/plugin-packaging-1.0.0.jar").toFile())) {
            xml = new String(jar.getInputStream(jar.getEntry("META-INF/maven/plugin.xml")).readAllBytes(),
                    StandardCharsets.UTF_8);
        }
        assertThat(xml).contains("<requiredJavaVersion>17</requiredJavaVersion>",
                "<requiredMavenVersion>3.6.3</requiredMavenVersion>",
                "<name>names</name>\n          <type>java.lang.String[]</type>",
                "<names implementation=\"java.lang.String[]\">${go.names}</names>",
                "<deprecated>No reason given</deprecated>");
        // no configuration for a parameter without property nor default value
        assertThat(xml).doesNotContain("<bare ");
        // the coordinates come from the path in the local repository
        assertThat(xml).contains("<groupId>org.apache.maven</groupId>\n      <artifactId>maven-plugin-api</artifactId>\n"
                + "      <type>jar</type>\n      <version>3.9.6</version>");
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
