package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.PomParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * An annotation processor jar that is not a reactor output was resolved from the local repository, so a missing or
 * unreadable one means the resolution failed: generation fails. A reactor processor is built in the same run and may
 * not exist yet.
 */
class ProcessorJarIntegrityTest {

    @TempDir
    Path tmp;

    private static final String PROCESSOR_POM = """
            <plugin><artifactId>maven-compiler-plugin</artifactId><version>3.13.0</version>
              <configuration><annotationProcessorPaths>
                <path><groupId>%s</groupId><artifactId>%s</artifactId><version>1.0</version></path>
              </annotationProcessorPaths></configuration></plugin>""";

    private static String pom(String artifactId, String plugin, String modules) {
        return "<project><modelVersion>4.0.0</modelVersion><groupId>org.example</groupId><artifactId>" + artifactId
                + "</artifactId><version>1.0</version><packaging>" + (modules.isEmpty() ? "jar" : "pom")
                + "</packaging>" + modules + "<build><plugins>" + plugin + "</plugins></build></project>";
    }

    /** A resolver that says the processor was resolved to {@code jar}, as Aether does for the local repository. */
    private static DependencyResolver resolvingTo(Path jar) {
        return new DependencyResolver() {
            @Override
            public List<String> resolveAnnotationProcessorPath(String groupId, String artifactId, String version,
                                                               List<org.apache.maven.model.Dependency> managed) {
                return List.of(jar.toString());
            }
        };
    }

    private Path singleModule(String plugin) throws IOException {
        Path project = Files.createDirectories(tmp.resolve("project"));
        Files.writeString(project.resolve("pom.xml"), pom("app", plugin, ""));
        return project;
    }

    @Test
    void aMissingRepositoryProcessorJarFailsGeneration() throws Exception {
        Path project = singleModule(PROCESSOR_POM.formatted("org.other", "proc"));
        Path jar = tmp.resolve("m2/org/other/proc/1.0/proc-1.0.jar");

        assertThatThrownBy(() -> new PomParser(project, resolvingTo(jar)).parseProject())
                .isInstanceOf(DependencyResolver.UnresolvedDependenciesException.class)
                .hasMessageContaining(jar.toString())
                .hasMessageContaining("does not exist")
                .hasMessageContaining("needed by 1 module: app");
    }

    @Test
    void anUnreadableRepositoryProcessorJarFailsGeneration() throws Exception {
        Path project = singleModule(PROCESSOR_POM.formatted("org.other", "proc"));
        Path jar = Files.createDirectories(tmp.resolve("m2/org/other/proc/1.0")).resolve("proc-1.0.jar");
        Files.writeString(jar, "not read");
        Files.setPosixFilePermissions(jar, PosixFilePermissions.fromString("---------"));
        assumeFalse(Files.isReadable(jar), "running as a user that reads everything");

        assertThatThrownBy(() -> new PomParser(project, resolvingTo(jar)).parseProject())
                .isInstanceOf(DependencyResolver.UnresolvedDependenciesException.class)
                .hasMessageContaining(jar.toString())
                .hasMessageContaining("not readable")
                .hasMessageContaining("needed by 1 module: app");
    }

    @Test
    void aReactorProcessorThatIsNotBuiltYetIsNotAnError() throws Exception {
        Path project = Files.createDirectories(tmp.resolve("reactor"));
        Files.writeString(project.resolve("pom.xml"), pom("parent", "",
                "<modules><module>proc</module><module>app</module></modules>"));
        Files.createDirectories(project.resolve("proc"));
        Files.writeString(project.resolve("proc/pom.xml"), pom("proc", "", ""));
        Files.createDirectories(project.resolve("app"));
        Files.writeString(project.resolve("app/pom.xml"), pom("app", PROCESSOR_POM.formatted("org.example", "proc"), ""));
        Path installed = tmp.resolve("m2/org/example/proc/1.0/proc-1.0.jar");
        DependencyResolver resolver = new DependencyResolver() {
            @Override
            public String expectedArtifactPath(String groupId, String artifactId, String version, String extension) {
                return tmp.resolve("m2").resolve(groupId.replace('.', '/')).resolve(artifactId).resolve(version)
                        .resolve(artifactId + "-" + version + "." + extension).toString();
            }
        };

        List<ModuleInfo> modules = new PomParser(project, resolver).parseProject();

        assertThat(installed).doesNotExist();
        ModuleInfo app = modules.stream().filter(m -> m.getArtifactId().equals("app")).findFirst().orElseThrow();
        assertThat(app.getAnnotationProcessorPaths()).contains(installed.toString());
        assertThat(resolver.hasUnresolved()).isFalse();
    }
}
