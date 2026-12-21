package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.QravenCli;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class ChildShutdownHookTest {

    @Test
    void hookDestroysChildAndDescendants() throws Exception {
        Assumptions.assumeTrue(!System.getProperty("os.name").toLowerCase().contains("win"));
        // sh with a non-exec'd grandchild sleep
        Process child = new ProcessBuilder("sh", "-c", "sleep 60 & echo ready; wait").start();
        try {
            // the shell prints this once the background sleep is forked: no polling
            String line = new java.io.BufferedReader(new java.io.InputStreamReader(child.getInputStream())).readLine();
            assertThat(line).isEqualTo("ready");
            ProcessHandle grandchild = child.descendants().findFirst().orElse(null);
            Assumptions.assumeTrue(grandchild != null, "shell exec'd the sleep directly");

            QravenCli.destroyOnShutdown(child).run();

            assertThat(child.waitFor(60, TimeUnit.SECONDS)).isTrue();
            grandchild.onExit().get(60, TimeUnit.SECONDS);
            assertThat(grandchild.isAlive()).isFalse();
        } finally {
            child.descendants().forEach(ProcessHandle::destroyForcibly);
            child.destroyForcibly();
        }
    }
}
