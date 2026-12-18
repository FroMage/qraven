package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.PomParser;
import io.github.fromage.qraven.hardcoded.StateStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** When an incremental parse falls back to a full one, none of its model tasks may keep running. */
class IncrementalFallbackStopsTasksTest {

    private static final String VERSION = "1.2.3";
    private static final String KEY = "environment-1";

    private static ModuleInfo module(String artifactId, Path pom) {
        ModuleInfo m = new ModuleInfo();
        m.setGroupId("com.test");
        m.setArtifactId(artifactId);
        m.setVersion("1.0");
        m.setPomFile(pom);
        return m;
    }

    @Test
    void fallbackStopsRunningAndQueuedModelTasks(@TempDir Path root) throws Exception {
        Path dir = root.toAbsolutePath();
        List<String> names = List.of("a", "b", "c", "d");
        StringBuilder rootPom = new StringBuilder("""
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.test</groupId><artifactId>parent</artifactId><version>1.0</version>
                  <packaging>pom</packaging>
                  <modules>
                """);
        List<ModuleInfo> stored = new ArrayList<>();
        stored.add(module("parent", dir.resolve("pom.xml")));
        for (String n : names) {
            rootPom.append("    <module>").append(n).append("</module>\n");
            Files.createDirectories(dir.resolve(n));
            Files.writeString(dir.resolve(n).resolve("pom.xml"), """
                    <project xmlns="http://maven.apache.org/POM/4.0.0">
                      <modelVersion>4.0.0</modelVersion>
                      <parent><groupId>com.test</groupId><artifactId>parent</artifactId><version>1.0</version></parent>
                      <artifactId>%s</artifactId>
                    </project>
                    """.formatted(n));
            stored.add(module(n, dir.resolve(n).resolve("pom.xml")));
        }
        rootPom.append("  </modules>\n</project>\n");
        Files.writeString(dir.resolve("pom.xml"), rootPom.toString());

        Path stateFile = dir.resolve("state.cbor");
        StateStore.write(stateFile, VERSION, dir, KEY, stored);
        StateStore.State state = StateStore.read(stateFile, VERSION, dir, KEY).orElseThrow();

        // Two workers, five dirty modules (no stored input hashes): the first task fails once the second one is
        // running. Every other task blocks until interrupted (or 5 s). The worker of the failed task may pick up
        // a third task before the fallback happens, but after it no task may start and all started ones must be
        // interrupted: with a plain shutdown() the queued tasks would start and nothing would be interrupted.
        AtomicInteger started = new AtomicInteger();
        CountDownLatch secondStarted = new CountDownLatch(1);
        CountDownLatch neverReleased = new CountDownLatch(1);
        AtomicInteger interrupted = new AtomicInteger();
        PomParser parser = new PomParser(dir, new DependencyResolver());
        parser.setThreads(2);
        parser.setIncrementalModelTaskHook(pom -> {
            int n = started.incrementAndGet();
            try {
                if (n == 1) {
                    if (!secondStarted.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("the second task never started");
                    }
                    throw new IllegalStateException("model of module 1 failed");
                }
                if (n == 2) {
                    secondStarted.countDown();
                }
                neverReleased.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted.incrementAndGet();
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });

        PomParser.IncrementalResult result = parser.parseIncremental(state);

        assertThat(result.usable()).isFalse();
        assertThat(result.fallbackReason()).contains("a module model failed to build");
        int startedAtFallback = started.get();
        assertThat(startedAtFallback).as("tasks 4 and 5 stay queued and are dropped").isLessThanOrEqualTo(3);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (interrupted.get() < startedAtFallback - 1 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(interrupted.get()).as("every in-flight task is interrupted by the fallback")
                .isEqualTo(startedAtFallback - 1);
        assertThat(started.get()).as("nothing starts after the fallback").isEqualTo(startedAtFallback);
    }
}
