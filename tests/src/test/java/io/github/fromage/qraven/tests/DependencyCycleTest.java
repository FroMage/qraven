package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.runtime.BuildOrchestrator;
import io.github.fromage.qraven.hardcoded.runtime.BuildRuntime;
import io.github.fromage.qraven.hardcoded.runtime.ModuleBuild;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DependencyCycleTest {

    @TempDir
    Path projectRoot;

    private StubModuleBuild module(String artifactId) {
        return new StubModuleBuild(new BuildRuntime(projectRoot), "com.test", artifactId, "1.0.0");
    }

    @Test
    void cycleFailsWithModuleNamesInsteadOfHanging() {
        List<ModuleBuild> modules = new ArrayList<>(List.of(
                module("a").withModuleDeps("b"),
                module("b").withModuleDeps("c"),
                module("c").withModuleDeps("b"),
                module("d").withModuleDeps("a")));

        assertThatThrownBy(() -> new BuildOrchestrator(1).buildAll(modules, null, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cycle")
                .hasMessageContaining("b")
                .hasMessageContaining("c");
    }

    @Test
    void selfDependencyFails() {
        List<ModuleBuild> modules = new ArrayList<>(List.of(module("a").withModuleDeps("a")));

        assertThatThrownBy(() -> new BuildOrchestrator(1).buildAll(modules, null, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("a -> a");
    }

    @Test
    void testJarCycleFailsWithModuleNames() {
        List<ModuleBuild> modules = new ArrayList<>(List.of(
                module("a").withTestJarDeps("b"),
                module("b").withTestJarDeps("a")));

        assertThatThrownBy(() -> new BuildOrchestrator(1).buildAll(modules, null, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cycle")
                .hasMessageContaining("a -> b -> a");
    }

    /**
     * Shaped like Quarkus: agroal-deployment has a test-scope dependency on h2-deployment, which depends on h2,
     * whose deployment classpath is wired to agroal-deployment. Following every edge there is a loop, but the
     * test edge never blocks a main build, so the build cannot hang and must not be rejected.
     */
    @Test
    void testScopeEdgeClosingALoopIsNotACycle() {
        String agroalDeployment = "$HOME/.m2/repository/com/test/agroal-deployment/1.0.0/agroal-deployment-1.0.0.jar";
        List<ModuleBuild> modules = new ArrayList<>(List.of(
                module("agroal-deployment").withTestModuleDeps("h2-deployment"),
                module("h2-deployment").withModuleDeps("h2"),
                module("h2").withExtensionPlugin().withDeploymentClasspath(agroalDeployment)));

        assertThatCode(() -> new BuildOrchestrator(1).buildAll(modules, null, false)).doesNotThrowAnyException();
    }
}
