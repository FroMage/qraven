package io.github.fromage.qraven.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.fromage.qraven.hardcoded.runtime.BuildOrchestrator;
import io.github.fromage.qraven.hardcoded.runtime.BuildRuntime;
import io.github.fromage.qraven.hardcoded.runtime.ModuleBuild;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The build log is released on every path, including a build that throws (issue #55). */
class BuildLogClosedTest {

    @TempDir
    Path projectRoot;

    private static class ThrowingModule extends StubModuleBuild {
        ThrowingModule(BuildRuntime runtime) {
            super(runtime, "com.test", "boom", "1.0.0");
        }

        @Override
        protected void doBuild() {
            throw new IllegalStateException("build blew up");
        }
    }

    /** Number of open file descriptors of this JVM that point at the given file. */
    private static long openHandlesOn(Path file) throws IOException {
        Path real = file.toRealPath();
        try (Stream<Path> fds = Files.list(Path.of("/proc/self/fd"))) {
            return fds.filter(fd -> {
                try {
                    return Files.readSymbolicLink(fd).equals(real);
                } catch (IOException | RuntimeException e) {
                    return false;
                }
            }).count();
        }
    }

    @Test
    void logIsClosedWhenTheBuildThrows() throws IOException {
        assumeTrue(Files.isDirectory(Path.of("/proc/self/fd")), "needs /proc");
        BuildRuntime runtime = new BuildRuntime(projectRoot);
        List<ModuleBuild> modules = new java.util.ArrayList<>(List.of(new ThrowingModule(runtime)));

        assertThatThrownBy(() -> new BuildOrchestrator(1).buildAll(modules, null, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("build blew up");

        Path log = projectRoot.resolve("target/qraven/build.log");
        assertThat(log).exists();
        assertThat(openHandlesOn(log)).as("open handles on build.log").isZero();
    }
}
