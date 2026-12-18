package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.runtime.BuildOrchestrator;
import io.github.fromage.qraven.hardcoded.runtime.BuildRuntime;
import io.github.fromage.qraven.hardcoded.runtime.ModuleBuild;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/** A module whose build throws outside doBuild's try must still end up with a failure message to report. */
class UnrecordedFailureTest {

    @TempDir
    Path projectRoot;

    /** Test compilation fails with an exception before it reaches the code that records a failure message. */
    private static class ThrowingTestCompilation extends StubModuleBuild {
        ThrowingTestCompilation(BuildRuntime runtime, String artifactId) {
            super(runtime, "com.test", artifactId, "1.0.0");
        }

        @Override
        protected void doBuild() {
            markBuilt();
        }

        @Override
        protected void doTestCompilation() {
            throw new IllegalStateException("progress display exploded");
        }
    }

    private List<ModuleBuild> modules() {
        BuildRuntime runtime = new BuildRuntime(projectRoot);
        StubModuleBuild dep = new StubModuleBuild(runtime, "com.test", "dep", "1.0.0");
        ThrowingTestCompilation broken = new ThrowingTestCompilation(runtime, "broken");
        broken.withTestModuleDeps("dep");
        List<ModuleBuild> modules = List.of(dep, broken);
        Map<String, ModuleBuild> byId = new LinkedHashMap<>();
        modules.forEach(m -> byId.put(m.artifactId(), m));
        BuildOrchestrator.wireDependencies(modules, byId);
        dep.markPreBuilt();
        return modules;
    }

    @Test
    void exceptionBeforeTheTryBlockOfTestCompilationBecomesTheFailureMessage() {
        List<ModuleBuild> modules = modules();
        ModuleBuild broken = modules.get(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<?>[] futures = modules.stream().map(m -> m.buildAsync(executor))
                    .toArray(CompletableFuture[]::new);

            BuildOrchestrator.awaitBuilds(modules, futures);
        } finally {
            executor.shutdown();
        }

        assertThat(broken.didSucceed()).isFalse();
        assertThat(broken.getFailureMessage())
                .contains("[broken] FAILED")
                .contains("IllegalStateException")
                .contains("progress display exploded");
        assertThat(BuildOrchestrator.failureReport(broken)).isEqualTo(broken.getFailureMessage());
        assertThat(modules.get(0).didSucceed()).isTrue();
        assertThat(modules.get(0).getFailureMessage()).isNull();
    }

    @Test
    void aFailureMessageAlreadyRecordedIsKept() {
        ModuleBuild broken = modules().get(1);

        broken.recordFailureIfAbsent(new RuntimeException("first"));
        broken.recordFailureIfAbsent(new RuntimeException("second"));

        assertThat(broken.getFailureMessage()).contains("first").doesNotContain("second");
    }

    @Test
    void aFailureWithoutAnyMessageIsStillReported() {
        ModuleBuild plain = new StubModuleBuild(new BuildRuntime(projectRoot), "com.test", "plain", "1.0.0");

        assertThat(plain.getFailureMessage()).isNull();
        assertThat(BuildOrchestrator.failureReport(plain)).contains("[plain] FAILED");
    }
}
