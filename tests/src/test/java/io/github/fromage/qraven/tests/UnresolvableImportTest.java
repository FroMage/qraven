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
        Process p = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), QravenCli.class.getName(),
                "-p", project.toString(), "-nb")
                .redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes());
        int exit = p.waitFor();

        assertThat(exit).as(output).isNotZero();
        assertThat(output).contains(project.resolve("pom.xml").toString());
        assertThat(output).contains("qraven.test.nonexistent:no-such-bom:9.9.9");
    }
}
