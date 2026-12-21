package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.DependencyResolver;

import org.apache.maven.model.Dependency;
import org.eclipse.aether.AbstractRepositoryListener;
import org.eclipse.aether.RepositoryEvent;
import org.eclipse.aether.repository.RemoteRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Threads asking for the same classpath at the same time resolve it once; different ones do not wait for each other. */
@Timeout(60)
class ConcurrentResolutionTest {

    @TempDir
    Path tmp;

    /** Records the jars Aether is asked to resolve and lets a test hold a resolution of a given artifact. */
    private static class Listener extends AbstractRepositoryListener {
        final List<String> requested = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void artifactResolving(RepositoryEvent event) {
            if ("jar".equals(event.getArtifact().getExtension())) {
                requested.add(event.getArtifact().getArtifactId());
                onJar(event.getArtifact().getArtifactId());
            }
        }

        void onJar(String artifactId) {
        }

        long count(String artifactId) {
            synchronized (requested) {
                return requested.stream().filter(artifactId::equals).count();
            }
        }
    }

    private void publish(String artifactId) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("remote/org/example/" + artifactId + "/1.0"));
        Files.writeString(dir.resolve(artifactId + "-1.0.pom"), "<project><modelVersion>4.0.0</modelVersion>"
                + "<groupId>org.example</groupId><artifactId>" + artifactId + "</artifactId><version>1.0</version>"
                + "</project>");
        Files.writeString(dir.resolve(artifactId + "-1.0.jar"), "jar");
    }

    private DependencyResolver resolver(Listener listener) throws Exception {
        RemoteRepository repo = new RemoteRepository.Builder("local", "default",
                tmp.resolve("remote").toUri().toString()).build();
        Constructor<DependencyResolver> c = DependencyResolver.class.getDeclaredConstructor(Path.class, List.class);
        c.setAccessible(true);
        DependencyResolver r = c.newInstance(tmp.resolve("m2"), List.of(repo));
        r.setRepositoryListener(listener);
        return r;
    }

    private static List<Dependency> deps(String... artifactIds) {
        List<Dependency> result = new ArrayList<>();
        for (String id : artifactIds) {
            Dependency d = new Dependency();
            d.setGroupId("org.example");
            d.setArtifactId(id);
            d.setVersion("1.0");
            result.add(d);
        }
        return result;
    }

    @Test
    void threadsAskingForTheSameClasspathAtTheSameTimeResolveItOnce() throws Exception {
        publish("one");
        publish("two");
        Listener listener = new Listener() {
            @Override
            void onJar(String artifactId) {
                // keep the first resolution in progress while the other threads ask for the same key
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        DependencyResolver resolver = resolver(listener);
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<List<DependencyResolver.ResolvedArtifact>>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return resolver.resolveCompileClasspath(deps("one", "two"), List.of());
                }));
            }
            start.countDown();
            List<DependencyResolver.ResolvedArtifact> first = results.get(0).get(30, TimeUnit.SECONDS);
            for (var f : results) {
                assertThat(f.get(30, TimeUnit.SECONDS)).isEqualTo(first);
            }
            assertThat(first).extracting(DependencyResolver.ResolvedArtifact::artifactId)
                    .containsExactly("one", "two");
        } finally {
            pool.shutdownNow();
        }
        assertThat(listener.count("one")).isEqualTo(1);
        assertThat(listener.count("two")).isEqualTo(1);
        assertThat(resolver.resolutionCacheStats()).contains("Compile cache: " + (threads - 1) + " hits, 1 misses");
    }

    @Test
    void threadsAskingForTheSameTestClasspathAtTheSameTimeResolveItOnce() throws Exception {
        publish("one");
        Listener listener = new Listener() {
            @Override
            void onJar(String artifactId) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        DependencyResolver resolver = resolver(listener);
        int threads = 6;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return resolver.resolveTestClasspath(deps("one"), List.of());
                }));
            }
            start.countDown();
            for (var f : results) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(listener.count("one")).isEqualTo(1);
    }

    @Test
    void aFailedResolutionIsNotCachedAndALaterAskRetriesIt() throws Exception {
        publish("one");
        Listener listener = new Listener();
        DependencyResolver resolver = resolver(listener);
        // "missing" is not published: resolution fails, partly
        List<Dependency> dependencies = deps("one", "missing");

        resolver.resolveCompileClasspath(dependencies, List.of());
        long firstAsk = listener.count("missing");
        resolver.resolveCompileClasspath(dependencies, List.of());

        assertThat(firstAsk).isPositive();
        assertThat(listener.count("missing")).isGreaterThan(firstAsk);
        assertThat(resolver.hasUnresolved()).isTrue();
    }

    @Test
    void differentClasspathsAreResolvedInParallel() throws Exception {
        publish("a");
        publish("b");
        // each resolution waits for the other to be in progress: they only finish if they run at the same time
        CountDownLatch both = new CountDownLatch(2);
        Listener listener = new Listener() {
            @Override
            void onJar(String artifactId) {
                both.countDown();
                try {
                    if (!both.await(20, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("the other resolution did not start: resolutions are serialized");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        DependencyResolver resolver = resolver(listener);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> a = pool.submit(() -> resolver.resolveCompileClasspath(deps("a"), List.of()));
            Future<?> b = pool.submit(() -> resolver.resolveCompileClasspath(deps("b"), List.of()));
            a.get(30, TimeUnit.SECONDS);
            b.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(both.getCount()).isZero();
        assertThat(listener.count("a")).isEqualTo(1);
        assertThat(listener.count("b")).isEqualTo(1);
    }
}
