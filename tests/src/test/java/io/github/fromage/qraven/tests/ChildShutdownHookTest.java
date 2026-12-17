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
        Process child = new ProcessBuilder("sh", "-c", "sleep 60; echo done").start();
        try {
            long deadline = System.currentTimeMillis() + 5000;
            while (child.descendants().count() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            ProcessHandle grandchild = child.descendants().findFirst().orElse(null);
            Assumptions.assumeTrue(grandchild != null, "shell exec'd the sleep directly");

            QravenCli.destroyOnShutdown(child).run();

            assertThat(child.waitFor(5, TimeUnit.SECONDS)).isTrue();
            grandchild.onExit().get(5, TimeUnit.SECONDS);
            assertThat(grandchild.isAlive()).isFalse();
        } finally {
            child.descendants().forEach(ProcessHandle::destroyForcibly);
            child.destroyForcibly();
        }
    }
}
