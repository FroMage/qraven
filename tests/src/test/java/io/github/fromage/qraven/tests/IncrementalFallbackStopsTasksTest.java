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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** When an incremental parse falls back to a full one, none of its model tasks may keep running. */
class IncrementalFallbackStopsTasksTest {

    private static final String VERSION = "1.2.3";
    /** Only a deadlock guard: nothing is expected to take this long. */
    private static final long GUARD_SECONDS = 60;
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

        // Two workers, four dirty modules besides the parent (no stored input hashes): the parent's task, the
        // first submitted, fails once another task is running. Every other task blocks until interrupted. The
        // worker of the failed task may or may not pick up a further task before the fallback shuts the pool
        // down, so 2 or 3 tasks start; but at least two must stay queued and be dropped, and every started task
        // other than the failed one must be interrupted. With a plain shutdown() the queued tasks would start
        // and nothing would be interrupted.
        // Nothing here depends on durations: the events are signalled, the timeouts only guard against a deadlock.
        AtomicInteger started = new AtomicInteger();
        AtomicInteger interrupted = new AtomicInteger();
        Set<Thread> workers = ConcurrentHashMap.newKeySet();
        CountDownLatch secondStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1); // only counted down by the test cleanup
        // The incremental parse waits for the tasks in submission order, so the one that fails is the first
        // submitted (the parent): the first one waited for must fail, or the fallback only happens when others end.
        Path failing = dir.resolve("pom.xml");
        PomParser parser = new PomParser(dir, new DependencyResolver());
        parser.setThreads(2);
        parser.setIncrementalModelTaskHook(pom -> {
            workers.add(Thread.currentThread());
            int n = started.incrementAndGet();
            try {
                if (pom.toAbsolutePath().equals(failing)) {
                    if (!secondStarted.await(GUARD_SECONDS, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("no other task ever started");
                    }
                    throw new IllegalStateException("model of the parent failed");
                }
                secondStarted.countDown();
                if (release.await(GUARD_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("task " + n + " was released instead of interrupted");
                }
                throw new IllegalStateException("task " + n + " was never interrupted");
            } catch (InterruptedException e) {
                interrupted.incrementAndGet();
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });

        try {
            PomParser.IncrementalResult result = parser.parseIncremental(state);

            assertThat(result.usable()).isFalse();
            assertThat(result.fallbackReason()).contains("a module model failed to build");
            // The pool threads only end once their current task is over and the queue is empty (shutdownNow
            // drained it), so after joining them the counters are final: no task can still be about to start.
            // Both tasks 1 and 2 ran at the same time, hence on the two distinct workers.
            assertThat(workers).hasSize(2);
            for (Thread worker : workers) {
                worker.join(TimeUnit.SECONDS.toMillis(GUARD_SECONDS));
                assertThat(worker.isAlive()).as("worker %s ended: its running task was interrupted", worker.getName())
                        .isFalse();
            }
            assertThat(started.get()).as("tasks 4 and 5 stay queued and are dropped").isBetween(2, 3);
            assertThat(interrupted.get()).as("every in-flight task is interrupted by the fallback")
                    .isEqualTo(started.get() - 1);
        } finally {
            release.countDown();
        }
    }
}
