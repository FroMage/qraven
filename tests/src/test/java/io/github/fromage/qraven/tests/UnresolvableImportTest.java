package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.QravenCli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** A module whose BOM import cannot be resolved must fail generation, not get a partial model. */
class UnresolvableImportTest {

    @Test
    void unresolvableBomImport_failsGenerationNamingModuleAndImport(@TempDir Path project) throws Exception {
        Files.writeString(project.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>t</groupId>
                  <artifactId>broken-bom</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>qraven.test.nonexistent</groupId>
                        <artifactId>no-such-bom</artifactId>
                        <version>9.9.9</version>
                        <type>pom</type>
                        <scope>import</scope>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>qraven.test.nonexistent</groupId>
                      <artifactId>managed-lib</artifactId>
                    </dependency>
                  </dependencies>
                </project>
                """);
        Run r = generate(project);
        int exit = r.exit();
        String output = r.output();

        assertThat(exit).as(output).isNotZero();
        assertThat(output).contains(project.resolve("pom.xml").toString());
        assertThat(output).contains("qraven.test.nonexistent:no-such-bom:9.9.9");
    }

    private record Run(int exit, String output) {
    }

    private static Run generate(Path project, String... extra) throws Exception {
        java.util.List<String> cmd = new java.util.ArrayList<>(java.util.List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), TestEnv.HOME_ARG,
                "-cp", System.getProperty("java.class.path"), QravenCli.class.getName(),
                "-p", project.toString(), "-nb"));
        cmd.addAll(java.util.List.of(extra));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes());
        return new Run(p.waitFor(), output);
    }

    private static String pom(String artifactId, String dependencies) {
        return """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>t</groupId>
                  <artifactId>%s</artifactId>
                  <version>1</version>
                  <dependencies>%s</dependencies>
                </project>
                """.formatted(artifactId, dependencies);
    }

    private static final String VERSIONLESS = """
            <dependency><groupId>qraven.test.nonexistent</groupId><artifactId>managed-lib</artifactId></dependency>""";

    /** Any ERROR level model building problem makes the module unusable, not only an unresolvable import. */
    @Test
    void versionlessDependency_failsGeneration(@TempDir Path project) throws Exception {
        Files.writeString(project.resolve("pom.xml"), pom("no-version", VERSIONLESS));

        Run r = generate(project);

        assertThat(r.exit()).as(r.output()).isNotZero();
        assertThat(r.output()).contains(project.resolve("pom.xml").toString())
                .contains("not usable")
                .contains("dependencies.dependency.version");
        // reported once as the error, not also as a warning
        assertThat(r.output()).doesNotContain("WARNING: Model building problems");
    }

    /** Incremental generation must not write a module with model errors to the state as if it were complete. */
    @Test
    void incrementalGeneration_failsOnModuleWithModelErrors(@TempDir Path project) throws Exception {
        Files.writeString(project.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>t</groupId>
                  <artifactId>parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <modules><module>child</module></modules>
                </project>
                """);
        Path child = project.resolve("child");
        Files.createDirectories(child);
        Files.writeString(child.resolve("pom.xml"), pom("child", ""));
        assertThat(generate(project, "-i").exit()).isZero();

        Files.writeString(child.resolve("pom.xml"), pom("child", VERSIONLESS));
        Run r = generate(project, "-i");

        assertThat(r.exit()).as(r.output()).isNotZero();
        assertThat(r.output()).contains(child.resolve("pom.xml").toString()).contains("not usable");
        assertThat(Files.exists(project.resolve("target/qraven/generation.complete")))
                .as("the generation is not marked complete").isFalse();
    }
}
