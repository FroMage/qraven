package io.github.fromage.qraven.hardcoded;

import org.apache.maven.model.Dependency;
import org.apache.maven.model.building.ModelBuilder;
import org.eclipse.aether.impl.ArtifactDescriptorReader;
import org.eclipse.aether.repository.RemoteRepository;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Aether's descriptor reader reads dependency poms through one model builder, whose validator keeps an
 * unsynchronized HashSet of validated ids. Resolving from several threads corrupted it
 * ({@code ClassCastException: HashMap$Node cannot be cast to HashMap$TreeNode}).
 */
class ConcurrentDescriptorReadingTest {

    @TempDir
    Path tmp;

    @Test
    void descriptorReaderUsesAModelBuilderPerThread() throws Exception {
        ArtifactDescriptorReader reader =
                DependencyResolver.newServiceLocator().getService(ArtifactDescriptorReader.class);
        Field field = reader.getClass().getDeclaredField("modelBuilder");
        field.setAccessible(true);
        ModelBuilder builder = (ModelBuilder) field.get(reader);

        assertThat(builder).isInstanceOf(ThreadLocalModelBuilder.class);
        ThreadLocalModelBuilder shared = (ThreadLocalModelBuilder) builder;
        ModelBuilder mine = shared.delegate();
        AtomicReference<ModelBuilder> other = new AtomicReference<>();
        Thread t = new Thread(() -> other.set(shared.delegate()));
        t.start();
        t.join();

        assertThat(shared.delegate()).isSameAs(mine);
        assertThat(other.get()).isNotNull().isNotSameAs(mine);
    }

    @Test
    @Timeout(60)
    void manyThreadsResolvingDistinctGraphsThroughOneResolver() throws Exception {
        assertThat(stress(tmp, 16, 2, 30, 40)).isEmpty();
    }

    /** The long run, opt-in: -Dqraven.stress=true, optionally -Dqraven.stress.deps=n -Dqraven.stress.rounds=n. */
    @Test
    @Timeout(1800)
    void longStress() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("qraven.stress"));
        int deps = Integer.getInteger("qraven.stress.deps", 100);
        int ballast = Integer.getInteger("qraven.stress.ballast", 40);
        int rounds = Integer.getInteger("qraven.stress.rounds", 20);
        List<String> problems = new ArrayList<>();
        for (int i = 0; i < rounds; i++) {
            Path dir = Files.createDirectory(tmp.resolve("round" + i));
            problems.addAll(stress(dir, 16, 2, deps, ballast));
        }
        assertThat(problems).isEmpty();
    }

    /**
     * Resolves, from {@code threads} threads at once through one DependencyResolver, {@code requests} requests per
     * thread of {@code deps} distinct artifacts each from a file:// repository. Every pom also declares {@code ballast}
     * test-scoped dependencies (not followed, but their ids are validated), so the validator sees many distinct ids.
     *
     * @return what went wrong, empty if nothing
     */
    static List<String> stress(Path dir, int threads, int requests, int deps, int ballast) throws Exception {
        return stress(dir, threads, requests, deps, ballast, null);
    }

    /** @param inspector called with the resolver once everything has been resolved, or null */
    static List<String> stress(Path dir, int threads, int requests, int deps, int ballast,
                               java.util.function.Consumer<DependencyResolver> inspector) throws Exception {
        Path repo = Files.createDirectory(dir.resolve("repo"));
        List<List<Dependency>> work = new ArrayList<>();
        for (int t = 0; t < threads * requests; t++) {
            List<Dependency> list = new ArrayList<>();
            for (int d = 0; d < deps; d++) {
                String artifactId = "lib-" + t + "-" + d;
                Path artifactDir = Files.createDirectories(repo.resolve("stress").resolve("g" + t)
                        .resolve(artifactId).resolve("1"));
                StringBuilder ballastDeps = new StringBuilder();
                for (int b = 0; b < ballast; b++) {
                    ballastDeps.append("<dependency><groupId>ballast.g").append(t).append("</groupId><artifactId>b-")
                            .append(t).append('-').append(d).append('-').append(b)
                            .append("</artifactId><version>1</version><scope>test</scope></dependency>");
                }
                Files.writeString(artifactDir.resolve(artifactId + "-1.pom"), """
                        <project>
                          <modelVersion>4.0.0</modelVersion>
                          <groupId>stress.g%d</groupId>
                          <artifactId>%s</artifactId>
                          <version>1</version>
                          <dependencies>%s</dependencies>
                        </project>
                        """.formatted(t, artifactId, ballastDeps));
                Files.write(artifactDir.resolve(artifactId + "-1.jar"), new byte[0]);
                Dependency dep = new Dependency();
                dep.setGroupId("stress.g" + t);
                dep.setArtifactId(artifactId);
                dep.setVersion("1");
                list.add(dep);
            }
            work.add(list);
        }

        DependencyResolver resolver = new DependencyResolver(Files.createDirectory(dir.resolve("local")),
                List.of(new RemoteRepository.Builder("stress", "default", repo.toUri().toString()).build()));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<String> problems = new ArrayList<>();
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            CountDownLatch go = new CountDownLatch(1);
            for (int t = 0; t < threads; t++) {
                int first = t * requests;
                futures.add(pool.submit((Callable<Integer>) () -> {
                    go.await();
                    int resolved = 0;
                    for (int r = 0; r < requests; r++) {
                        resolved += resolver.resolveCompileClasspath(work.get(first + r), List.of()).size();
                    }
                    return resolved;
                }));
            }
            go.countDown();
            for (Future<Integer> f : futures) {
                try {
                    int resolved = f.get(120, TimeUnit.SECONDS);
                    if (resolved != requests * deps) {
                        problems.add("resolved " + resolved + " instead of " + requests * deps);
                    }
                } catch (ExecutionException e) {
                    problems.add(String.valueOf(e.getCause()));
                } catch (TimeoutException e) {
                    problems.add("stuck (infinite loop in a corrupted HashMap?)");
                    f.cancel(true);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        if (inspector != null) {
            inspector.accept(resolver);
        }
        if (resolver.hasUnresolved()) {
            problems.add(resolver.unresolvedReport());
        }
        return problems;
    }
}
