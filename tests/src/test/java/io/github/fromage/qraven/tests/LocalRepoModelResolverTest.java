package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.LocalRepoModelResolver;

import org.apache.maven.model.building.FileModelSource;
import org.apache.maven.model.building.ModelSource;
import org.apache.maven.model.resolution.UnresolvableModelException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalRepoModelResolverTest {

    @TempDir
    Path tmp;

    @Test
    void reactorPomIsOnlyUsedForItsOwnVersion() throws Exception {
        Path reactorPom = Files.writeString(tmp.resolve("reactor-pom.xml"), "<project/>");
        Path localRepo = tmp.resolve("repo");
        Path repoPom = localRepo.resolve("com/test/parent/2.0/parent-2.0.pom");
        Files.createDirectories(repoPom.getParent());
        Files.writeString(repoPom, "<project/>");

        var resolver = new LocalRepoModelResolver(localRepo, null,
                Map.of("com.test:parent:1.0", reactorPom));

        assertThat(file(resolver.resolveModel("com.test", "parent", "1.0"))).isEqualTo(reactorPom);
        // a different version must not resolve to the reactor source
        assertThat(file(resolver.resolveModel("com.test", "parent", "2.0"))).isEqualTo(repoPom);
        assertThatThrownBy(() -> resolver.resolveModel("com.test", "parent", "3.0"))
                .isInstanceOf(UnresolvableModelException.class);
    }

    @Test
    void gaKeyedReactorPomMatchesAnyVersion() throws IOException, UnresolvableModelException {
        Path reactorPom = Files.writeString(tmp.resolve("reactor-pom.xml"), "<project/>");
        var resolver = new LocalRepoModelResolver(tmp.resolve("repo"), null,
                Map.of("com.test:parent", reactorPom));
        assertThat(file(resolver.resolveModel("com.test", "parent", "1.0"))).isEqualTo(reactorPom);
    }

    private static Path file(ModelSource source) {
        return ((FileModelSource) source).getFile().toPath();
    }
}
