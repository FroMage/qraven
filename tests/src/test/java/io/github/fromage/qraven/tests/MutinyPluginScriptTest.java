package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.runtime.BuildRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MutinyPluginScriptTest {

    private static void jar(Path m2, String ver) throws Exception {
        Path d = m2.resolve("io/quarkus/quarkus-grpc-protoc-plugin/" + ver);
        Files.createDirectories(d);
        Files.writeString(d.resolve("quarkus-grpc-protoc-plugin-" + ver + "-shaded.jar"), "x");
    }

    @Test
    void picksHighestVersionQuotesPathsAndUsesJavaHome(@TempDir Path tmp) throws Exception {
        Path m2 = tmp.resolve("my home's dir");
        jar(m2, "3.9.0");
        jar(m2, "3.10.1");
        jar(m2, "3.2.0");
        String script = Files.readString(BuildRuntime.createMutinyPluginScript(m2, List.of()));
        assertThat(script).contains("/3.10.1/quarkus-grpc-protoc-plugin-3.10.1-shaded.jar");
        assertThat(script).doesNotContain("3.9.0");
        assertThat(script).contains("'" + Path.of(System.getProperty("java.home"), "bin", "java") + "'");
        assertThat(script).contains("'\\''"); // embedded single quote escaped
        assertThat(script).doesNotContain("exec java ");
    }

    @Test
    void throwsWhenPluginMissing(@TempDir Path tmp) {
        assertThatThrownBy(() -> BuildRuntime.createMutinyPluginScript(tmp, List.of()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("quarkus-grpc-protoc-plugin");
    }
}
