package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.BuildFileGenerator;
import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.PomParser;
import io.github.fromage.qraven.hardcoded.QravenCli;

import org.eclipse.aether.AbstractRepositoryListener;
import org.eclipse.aether.RepositoryEvent;
import org.eclipse.aether.repository.RemoteRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** What a generation asks Aether for it asks once: the same artifact or classpath is not resolved again. */
class ResolutionOncePerGenerationTest {

    @TempDir
    Path tmp;

    /** Records the artifacts Aether is asked to resolve, as "artifactId:extension". */
    private static final class Counting extends AbstractRepositoryListener {
        final List<String> requested = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void artifactResolving(RepositoryEvent event) {
            requested.add(event.getArtifact().getArtifactId() + ":" + event.getArtifact().getExtension());
        }

        long count(String artifactAndExtension) {
            synchronized (requested) {
                return requested.stream().filter(artifactAndExtension::equals).count();
            }
        }
    }

    private void publish(String artifactId, String dependencyXml) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("remote/org/example/" + artifactId + "/1.0"));
        Files.writeString(dir.resolve(artifactId + "-1.0.pom"), "<project><modelVersion>4.0.0</modelVersion>"
                + "<groupId>org.example</groupId><artifactId>" + artifactId + "</artifactId><version>1.0</version>"
                + "<dependencies>" + dependencyXml + "</dependencies></project>");
        Files.writeString(dir.resolve(artifactId + "-1.0.jar"), "jar");
    }

    private DependencyResolver resolver(Counting listener) throws Exception {
        RemoteRepository repo = new RemoteRepository.Builder("local", "default",
                tmp.resolve("remote").toUri().toString()).build();
        Constructor<DependencyResolver> c = DependencyResolver.class.getDeclaredConstructor(Path.class, List.class);
        c.setAccessible(true);
        DependencyResolver r = c.newInstance(tmp.resolve("m2"), List.of(repo));
        r.setRepositoryListener(listener);
        return r;
    }

    @Test
    void aClasspathResolvedTwiceIsResolvedOnce() throws Exception {
        publish("dep", "");
        publish("app", "<dependency><groupId>org.example</groupId><artifactId>dep</artifactId>"
                + "<version>1.0</version></dependency>");
        Counting counting = new Counting();
        DependencyResolver resolver = resolver(counting);

        List<String> first = resolver.resolveAnnotationProcessorPath("org.example", "app", "1.0", null);
        List<String> second = resolver.resolveAnnotationProcessorPath("org.example", "app", "1.0", null);

        assertThat(first).hasSize(2);
        assertThat(second).isEqualTo(first);
        assertThat(counting.count("app:jar")).isEqualTo(1);
        assertThat(counting.count("dep:jar")).isEqualTo(1);
    }

    @Test
    void aPomResolvedTwiceIsResolvedOnce() throws Exception {
        publish("app", "");
        Counting counting = new Counting();
        DependencyResolver resolver = resolver(counting);

        Path first = resolver.resolvePom("org.example", "app", "1.0");
        Path second = resolver.resolvePom("org.example", "app", "1.0");

        assertThat(first).isNotNull().isEqualTo(second);
        assertThat(counting.count("app:pom")).isEqualTo(1);
    }

    @Test
    void aFailedResolutionIsAskedAgain() throws Exception {
        publish("app", "<dependency><groupId>org.example</groupId><artifactId>missing</artifactId>"
                + "<version>1.0</version></dependency>");
        Counting counting = new Counting();
        DependencyResolver resolver = resolver(counting);

        resolver.resolveAnnotationProcessorPath("org.example", "app", "1.0", null);
        long firstAsk = counting.count("missing:jar") + counting.count("missing:pom");
        resolver.resolveAnnotationProcessorPath("org.example", "app", "1.0", null);

        assertThat(firstAsk).isPositive();
        assertThat(counting.count("missing:jar") + counting.count("missing:pom")).isGreaterThan(firstAsk);
        assertThat(resolver.hasUnresolved()).isTrue();
    }

    @Test
    void theRuntimeClasspathIsResolvedOnceWhenTheBuildIsPackagedTwice() throws Exception {
        Path projectDir = BuildFileGeneratorTest.TEST_PROJECTS.resolve("simple-jar");
        Counting counting = new Counting();
        DependencyResolver resolver = new DependencyResolver();
        resolver.setRepositoryListener(counting);
        List<ModuleInfo> modules = new PomParser(projectDir, resolver).parseProject();
        counting.requested.clear();

        // the bootstrap build is packaged, then the main build, by generators sharing the resolver
        BuildFileGenerator bootstrap = new BuildFileGenerator(projectDir, tmp.resolve("out"), 1, resolver);
        bootstrap.generate(modules, "bootstrap");
        bootstrap.compileAndPackage("bootstrap");
        BuildFileGenerator main = new BuildFileGenerator(projectDir, tmp.resolve("out"), 1, resolver);
        main.generate(modules, "build");
        main.compileAndPackage("build");

        assertThat(counting.count("qraven-runtime:jar")).isEqualTo(1);
    }

    @Test
    void theBootstrapStatusOfEachModuleIsComputedOnce() throws Exception {
        List<String> asked = new ArrayList<>();
        DependencyResolver resolver = new DependencyResolver() {
            @Override
            public String resolveArtifactPath(String groupId, String artifactId, String version, String extension) {
                asked.add(artifactId);
                return null;
            }
        };
        List<ModuleInfo> modules = new ArrayList<>();
        for (String id : List.of("one", "two")) {
            ModuleInfo m = new ModuleInfo();
            m.setGroupId("com.test");
            m.setArtifactId(id);
            m.setVersion("1.0");
            m.setPackaging("jar");
            modules.add(m);
        }

        Map<ModuleInfo, String> statuses = QravenCli.bootstrapStatuses(modules, resolver);

        assertThat(statuses.values()).containsExactly("MISSING", "MISSING");
        assertThat(asked).containsExactlyInAnyOrder("one", "two");
    }
}
