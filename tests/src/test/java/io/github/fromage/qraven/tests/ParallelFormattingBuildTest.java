package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.BuildFileGenerator;
import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.PomParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Builds many independent modules with Java and Kotlin sources in parallel, with the formatter plugins
 * configured the way Quarkus does. Every module shares the same formatter helper, so this catches formatters
 * that are not thread safe, or that only work in isolation (classloader clashes with the build's own classpath).
 */
class ParallelFormattingBuildTest {

    private static final int MODULES = 12;
    private static final int THREADS = 8;

    private static final String FORMAT_XML = """
            <?xml version="1.0" encoding="UTF-8" standalone="no"?>
            <profiles version="21"><profile kind="CodeFormatterProfile" name="t" version="21">
            <setting id="org.eclipse.jdt.core.formatter.lineSplit" value="128"/>
            </profile></profiles>
            """;

    private static final String PARENT_POM = """
            <?xml version="1.0" encoding="UTF-8"?>
            <project xmlns="http://maven.apache.org/POM/4.0.0">
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.test.parallelformat</groupId>
                <artifactId>parallel-format-parent</artifactId>
                <version>1.0.0</version>
                <packaging>pom</packaging>
                <modules>
            %s
                </modules>
                <properties>
                    <kotlin.version>1.9.22</kotlin.version>
                    <maven.compiler.release>17</maven.compiler.release>
                    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                </properties>
                <build>
                    <plugins>
                        <plugin>
                            <groupId>net.revelc.code.formatter</groupId>
                            <artifactId>formatter-maven-plugin</artifactId>
                            <version>2.27.0</version>
                        </plugin>
                        <plugin>
                            <groupId>net.revelc.code</groupId>
                            <artifactId>impsort-maven-plugin</artifactId>
                            <version>1.13.0</version>
                        </plugin>
                        <plugin>
                            <groupId>com.diffplug.spotless</groupId>
                            <artifactId>spotless-maven-plugin</artifactId>
                            <version>2.43.0</version>
                        </plugin>
                        <plugin>
                            <groupId>org.jetbrains.kotlin</groupId>
                            <artifactId>kotlin-maven-plugin</artifactId>
                            <version>${kotlin.version}</version>
                        </plugin>
                    </plugins>
                </build>
            </project>
            """;

    private static final String MODULE_POM = """
            <?xml version="1.0" encoding="UTF-8"?>
            <project xmlns="http://maven.apache.org/POM/4.0.0">
                <modelVersion>4.0.0</modelVersion>
                <parent>
                    <groupId>com.test.parallelformat</groupId>
                    <artifactId>parallel-format-parent</artifactId>
                    <version>1.0.0</version>
                </parent>
                <artifactId>parallel-format-%d</artifactId>
                <dependencies>
                    <dependency>
                        <groupId>org.jetbrains.kotlin</groupId>
                        <artifactId>kotlin-stdlib</artifactId>
                        <version>${kotlin.version}</version>
                    </dependency>
                </dependencies>
            </project>
            """;

    private static final String UNFORMATTED_JAVA = """
            package com.test.parallelformat.m%1$d;

            import java.util.List;
            import java.io.File;

            public class Java%1$d {
                void   method( ) {}
                List<File>   files() { return null; }
            }
            """;

    private static final String UNFORMATTED_KOTLIN = """
            package   com.test.parallelformat.m%1$d

            class   Kotlin%1$d {
                fun   f( )   =   %1$d
            }
            """;

    @Test
    void javaAndKotlinModulesAreFormattedWhenBuiltInParallel(@TempDir Path projectDir, @TempDir Path outputDir)
            throws Exception {
        writeProject(projectDir);

        DependencyResolver resolver = new DependencyResolver();
        List<ModuleInfo> modules = new PomParser(projectDir, resolver).parseProject();
        BuildFileGenerator generator = new BuildFileGenerator(projectDir, outputDir, THREADS, resolver);
        generator.generate(modules);
        generator.compileAndPackage();

        Process process = new ProcessBuilder(
                ProcessHandle.current().info().command().orElse("java"), TestEnv.HOME_ARG,
                "-jar", outputDir.resolve("build.jar").toString(), "-t", String.valueOf(THREADS))
                .directory(projectDir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(outputDir.resolve("build.out").toFile())
                .start();
        int exitCode = process.waitFor();
        String output = Files.readString(outputDir.resolve("build.out"));
        assertThat(exitCode).as("build output:\n%s", output).isEqualTo(0);
        assertThat(output).doesNotContain("formatting failed");

        for (int i = 0; i < MODULES; i++) {
            Path module = projectDir.resolve("m" + i);
            String java = Files.readString(module.resolve("src/main/java/com/test/parallelformat/m" + i + "/Java" + i + ".java"));
            assertThat(java).as("Java source of module %d", i).contains("void method() {");
            // imports sorted by impsort: java.io before java.util
            assertThat(java.indexOf("import java.io.File;")).isLessThan(java.indexOf("import java.util.List;"));
            String kotlin = Files.readString(module.resolve("src/main/kotlin/com/test/parallelformat/m" + i + "/Kotlin" + i + ".kt"));
            assertThat(kotlin).as("Kotlin source of module %d", i).contains("fun f() = " + i);
        }
    }

    private static void writeProject(Path root) throws IOException {
        Path cfg = root.resolve("independent-projects/ide-config/src/main/resources/eclipse-format.xml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, FORMAT_XML);

        StringBuilder moduleList = new StringBuilder();
        for (int i = 0; i < MODULES; i++) {
            moduleList.append("        <module>m").append(i).append("</module>\n");
        }
        Files.writeString(root.resolve("pom.xml"), PARENT_POM.formatted(moduleList));

        for (int i = 0; i < MODULES; i++) {
            Path module = root.resolve("m" + i);
            Path javaDir = module.resolve("src/main/java/com/test/parallelformat/m" + i);
            Path kotlinDir = module.resolve("src/main/kotlin/com/test/parallelformat/m" + i);
            Files.createDirectories(javaDir);
            Files.createDirectories(kotlinDir);
            Files.writeString(module.resolve("pom.xml"), MODULE_POM.formatted(i));
            Files.writeString(javaDir.resolve("Java" + i + ".java"), UNFORMATTED_JAVA.formatted(i));
            Files.writeString(kotlinDir.resolve("Kotlin" + i + ".kt"), UNFORMATTED_KOTLIN.formatted(i));
        }
    }
}
