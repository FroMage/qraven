package io.github.fromage.qraven.hardcoded;

import org.apache.maven.repository.internal.MavenRepositorySystemUtils;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.connector.basic.BasicRepositoryConnectorFactory;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.Exclusion;
import org.eclipse.aether.impl.DefaultServiceLocator;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.RepositoryPolicy;
import org.eclipse.aether.transfer.ChecksumFailureException;
import org.eclipse.aether.repository.WorkspaceReader;
import org.eclipse.aether.repository.WorkspaceRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResolutionException;
import org.eclipse.aether.resolution.DependencyResult;
import org.eclipse.aether.spi.connector.RepositoryConnectorFactory;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.transport.file.FileTransporterFactory;
import org.eclipse.aether.transport.http.HttpTransporterFactory;
import org.eclipse.aether.transfer.AbstractTransferListener;
import org.eclipse.aether.transfer.TransferEvent;
import org.eclipse.aether.util.artifact.JavaScopes;
import org.eclipse.aether.util.filter.DependencyFilterUtils;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

public class DependencyResolver {

    private final RepositorySystem repoSystem;
    private final DefaultRepositorySystemSession session;
    private final List<RemoteRepository> remoteRepos;
    private final Path localRepoPath;
    private Set<String> reactorGAs = Set.of();
    private Consumer<String> warningConsumer;

    private final ConcurrentHashMap<String, CompletableFuture<List<ResolvedArtifact>>> resolutionCache = new ConcurrentHashMap<>();
    private final AtomicInteger cacheHits = new AtomicInteger();
    private final AtomicInteger cacheMisses = new AtomicInteger();

    private final ConcurrentHashMap<Long, List<Dependency>> managedDepsAetherCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<List<ResolvedArtifact>>> testDepCache = new ConcurrentHashMap<>();
    private final AtomicInteger testDepCacheHits = new AtomicInteger();
    private final AtomicInteger testDepCacheMisses = new AtomicInteger();

    private final AtomicInteger transferInitiated = new AtomicInteger();
    private final AtomicInteger transferSucceeded = new AtomicInteger();
    private final AtomicInteger transferFailed = new AtomicInteger();
    private final ConcurrentHashMap<String, String> transferDetails = new ConcurrentHashMap<>();

    /** An artifact that could not be resolved, and why. */
    public static final class Unresolved {
        public final String coordinates;
        public final String reason;
        public final Set<String> requiredBy = ConcurrentHashMap.newKeySet();

        Unresolved(String coordinates, String reason) {
            this.coordinates = coordinates;
            this.reason = reason;
        }
    }

    /** Thrown when generation cannot continue because dependencies are missing. */
    public static final class UnresolvedDependenciesException extends RuntimeException {
        public UnresolvedDependenciesException(String message) {
            super(message);
        }
    }

    private final ConcurrentHashMap<String, Unresolved> unresolved = new ConcurrentHashMap<>();
    private final ThreadLocal<String> currentModule = new ThreadLocal<>();

    /** Attributes failures recorded on this thread to the given module (null to stop). */
    public void setCurrentModule(String artifactId) {
        if (artifactId == null) {
            currentModule.remove();
        } else {
            currentModule.set(artifactId);
        }
    }

    /** Forget the failures recorded so far, e.g. when an attempt is abandoned and generation starts over. */
    public void clearUnresolved() {
        unresolved.clear();
    }

    public boolean hasUnresolved() {
        return !unresolved.isEmpty();
    }

    public List<Unresolved> unresolvedDependencies() {
        return unresolved.values().stream().sorted(Comparator.comparing(u -> u.coordinates)).toList();
    }

    public List<String> remoteRepositoryNames() {
        return remoteRepos.stream().map(r -> r.getId() + " (" + r.getUrl() + ")").toList();
    }

    /** Human-readable description of every unresolved artifact, used for the terminal and generate.log. */
    public String unresolvedReport() {
        List<Unresolved> all = unresolvedDependencies();
        StringBuilder sb = new StringBuilder();
        sb.append(all.size()).append(all.size() == 1 ? " dependency" : " dependencies")
                .append(" could not be resolved:\n");
        for (Unresolved u : all) {
            sb.append("\n  ").append(u.coordinates);
            if (!u.requiredBy.isEmpty()) {
                List<String> by = u.requiredBy.stream().sorted().toList();
                sb.append("\n    needed by ").append(by.size()).append(by.size() == 1 ? " module: " : " modules: ")
                        .append(by.stream().limit(5).collect(Collectors.joining(", ")))
                        .append(by.size() > 5 ? ", ..." : "");
            }
            String[] reasons = u.reason.split("\n");
            if (Arrays.stream(reasons).allMatch(r -> r.startsWith("Could not find artifact "))) {
                sb.append("\n    not found in any of the repositories searched");
            } else {
                for (String line : reasons) {
                    sb.append("\n    ").append(line);
                }
            }
        }
        sb.append("\n\nRepositories searched: ").append(String.join(", ", remoteRepositoryNames()))
                .append(", and the local repository ").append(localRepoPath).append('\n');
        sb.append("Qraven does not read settings.xml or the <repositories> declared in poms, so an artifact\n")
                .append("that Maven finds in a repository defined there will not be found by qraven.\n");
        return sb.toString();
    }

    private void recordFailure(String what, DependencyResolutionException e) {
        boolean recorded = false;
        DependencyResult result = e.getResult();
        if (result != null) {
            for (ArtifactResult ar : result.getArtifactResults()) {
                if (!ar.isResolved()) {
                    String reason = ar.getExceptions().stream().map(Exception::getMessage).distinct()
                            .collect(Collectors.joining("\n"));
                    record(ar.getRequest().getArtifact().toString(), reason.isEmpty() ? "not resolved" : reason);
                    recorded = true;
                }
            }
        }
        if (!recorded) {
            // e.g. a dependency's pom is missing, so the graph could not even be collected
            record(what, e.getMessage());
        }
    }

    /**
     * A jar that was resolved (so it is in the local repository) but is missing or unreadable now: the resolution
     * failed, which stops generation like any unresolved dependency, naming the jar and the module.
     */
    public void recordUnusableJar(String path, String module, String why) {
        Unresolved u = unresolved.computeIfAbsent(path, k -> new Unresolved(k, why));
        if (module != null) {
            u.requiredBy.add(module);
        }
    }

    private void record(String coordinates, String reason) {
        Unresolved u = unresolved.computeIfAbsent(coordinates, k -> new Unresolved(k, reason));
        String module = currentModule.get();
        if (module != null) {
            u.requiredBy.add(module);
        }
    }

    public DependencyResolver() {
        this(io.github.fromage.qraven.hardcoded.LocalRepository.path(), null);
    }

    /** @param repos the remote repositories, or null for the default ones (a test hook) */
    DependencyResolver(Path localRepoPath, List<RemoteRepository> repos) {
        this.localRepoPath = localRepoPath;

        DefaultServiceLocator locator = newServiceLocator();
        this.repoSystem = locator.getService(RepositorySystem.class);

        this.session = MavenRepositorySystemUtils.newSession();
        LocalRepository localRepo = new LocalRepository(localRepoPath.toFile());
        session.setLocalRepositoryManager(repoSystem.newLocalRepositoryManager(session, localRepo));

        session.setTransferListener(new AbstractTransferListener() {
            @Override
            public void transferInitiated(TransferEvent event) {
                transferInitiated.incrementAndGet();
                String resource = event.getResource().getRepositoryUrl()
                        + event.getResource().getResourceName();
                transferDetails.put(resource, event.getRequestType().name());
            }

            @Override
            public void transferSucceeded(TransferEvent event) {
                transferSucceeded.incrementAndGet();
            }

            @Override
            public void transferFailed(TransferEvent event) {
                transferFailed.incrementAndGet();
            }
        });

        for (String key : System.getProperties().stringPropertyNames()) {
            session.setSystemProperty(key, System.getProperty(key));
        }

        this.remoteRepos = repos != null ? repos : List.of(
                new RemoteRepository.Builder("central", "default",
                        "https://repo.maven.apache.org/maven2/").build(),
                new RemoteRepository.Builder("gradle", "default",
                        "https://repo.gradle.org/gradle/libs-releases/").build(),
                new RemoteRepository.Builder("confluent", "default",
                        "https://packages.confluent.io/maven/").build()
        );
    }

    /**
     * The service locator of the repository system. Its descriptor reader gets a model builder per thread, because
     * the default one is shared by all the resolving threads and its validator is not thread-safe.
     */
    static DefaultServiceLocator newServiceLocator() {
        DefaultServiceLocator locator = MavenRepositorySystemUtils.newServiceLocator();
        locator.addService(RepositoryConnectorFactory.class, BasicRepositoryConnectorFactory.class);
        locator.addService(TransporterFactory.class, FileTransporterFactory.class);
        locator.addService(TransporterFactory.class, HttpTransporterFactory.class);
        locator.setServices(org.apache.maven.model.building.ModelBuilder.class, new ThreadLocalModelBuilder());
        return locator;
    }

    public Path getLocalRepoPath() {
        return localRepoPath;
    }

    public void setReactorGAs(Set<String> reactorGAs) {
        this.reactorGAs = reactorGAs;
        if (!reactorGAs.isEmpty()) {
            session.setWorkspaceReader(new ReactorWorkspaceReader(reactorGAs, localRepoPath));
        }
    }

    public void setWarningConsumer(Consumer<String> consumer) {
        this.warningConsumer = consumer;
    }

    private void warn(String message) {
        if (warningConsumer != null) {
            warningConsumer.accept(message);
        } else {
            Status.warning(message);
        }
    }

    public record ResolvedArtifact(String groupId, String artifactId, String version, String filePath) {}

    public String resolutionCacheStats() {
        return "Compile cache: " + cacheHits.get() + " hits, "
                + cacheMisses.get() + " misses, "
                + resolutionCache.size() + " distinct keys"
                + "\nTest cache: " + testDepCacheHits.get() + " hits, "
                + testDepCacheMisses.get() + " misses, "
                + testDepCache.size() + " distinct keys"
                + "\nManaged deps cache: " + managedDepsAetherCache.size() + " sets cached"
                + "\nRemote transfers: " + transferInitiated.get() + " initiated, "
                + transferSucceeded.get() + " succeeded, "
                + transferFailed.get() + " failed";
    }

    public String transferStats() {
        StringBuilder sb = new StringBuilder();
        sb.append("Remote transfers: ").append(transferInitiated.get()).append(" initiated, ")
                .append(transferSucceeded.get()).append(" succeeded, ")
                .append(transferFailed.get()).append(" failed\n");
        if (!transferDetails.isEmpty()) {
            sb.append("Transfer details (").append(transferDetails.size()).append(" unique resources):\n");
            transferDetails.forEach((resource, type) ->
                    sb.append("  ").append(type).append(" ").append(resource).append("\n"));
        }
        return sb.toString();
    }

    public int getTransferCount() {
        return transferInitiated.get();
    }

    /**
     * Hash over every managed entry (g:a:v:type:classifier:scope:exclusions), so that lists differing in any
     * entry, such as a version in the middle, never share a cache entry. Allocation-free: it combines the
     * cached String hash codes into 64 bits.
     */
    private static long computeManagedFingerprint(List<org.apache.maven.model.Dependency> managedDependencies) {
        if (managedDependencies == null || managedDependencies.isEmpty()) return 0;
        long fp = managedDependencies.size();
        for (var dep : managedDependencies) {
            fp = fp * 0x9E3779B97F4A7C15L + Objects.hashCode(dep.getGroupId());
            fp = fp * 31 + Objects.hashCode(dep.getArtifactId());
            fp = fp * 31 + Objects.hashCode(dep.getVersion());
            fp = fp * 31 + Objects.hashCode(dep.getType());
            fp = fp * 31 + Objects.hashCode(dep.getClassifier());
            fp = fp * 31 + Objects.hashCode(dep.getScope());
            for (var excl : dep.getExclusions()) {
                fp = fp * 31 + Objects.hashCode(excl.getGroupId());
                fp = fp * 31 + Objects.hashCode(excl.getArtifactId());
            }
            fp ^= fp >>> 29;
        }
        return fp;
    }

    private List<Dependency> getAetherManagedDeps(List<org.apache.maven.model.Dependency> managedDependencies) {
        if (managedDependencies == null || managedDependencies.isEmpty()) return List.of();
        long fp = computeManagedFingerprint(managedDependencies);
        return managedDepsAetherCache.computeIfAbsent(fp, k -> {
            List<Dependency> result = new ArrayList<>();
            for (org.apache.maven.model.Dependency dep : managedDependencies) {
                if (!"import".equals(dep.getScope())
                        && !reactorGAs.contains(dep.getGroupId() + ":" + dep.getArtifactId())) {
                    result.add(toAetherDep(dep));
                }
            }
            return Collections.unmodifiableList(result);
        });
    }

    private String computeResolutionKey(String scope,
            List<org.apache.maven.model.Dependency> dependencies,
            List<org.apache.maven.model.Dependency> managedDependencies) {
        List<String> depKeys = new ArrayList<>(dependencies.size());
        for (org.apache.maven.model.Dependency dep : dependencies) {
            StringBuilder dk = new StringBuilder();
            dk.append(dep.getGroupId()).append(':').append(dep.getArtifactId())
                    .append(':').append(dep.getVersion()).append(':').append(dep.getScope());
            if (dep.getClassifier() != null && !dep.getClassifier().isEmpty()) {
                dk.append(':').append(dep.getClassifier());
            }
            if (dep.getType() != null && !"jar".equals(dep.getType())) {
                dk.append(':').append(dep.getType());
            }
            if (dep.getExclusions() != null && !dep.getExclusions().isEmpty()) {
                for (var excl : dep.getExclusions()) {
                    dk.append('!').append(excl.getGroupId()).append(':').append(excl.getArtifactId());
                }
            }
            depKeys.add(dk.toString());
        }
        // Not sorted: the resolved classpath follows the order the dependencies are declared in, and that
        // order matters (first wins for duplicate classes). Modules with the same dependencies in another order
        // must not share a cached result, or the order a module gets would depend on which one resolved first.
        long managedFp = computeManagedFingerprint(managedDependencies);
        return scope + "#" + managedFp + "|" + String.join("|", depKeys);
    }

    public List<ResolvedArtifact> resolveCompileClasspath(
            List<org.apache.maven.model.Dependency> dependencies,
            List<org.apache.maven.model.Dependency> managedDependencies) {

        String cacheKey = computeResolutionKey("compile", dependencies, managedDependencies);
        return resolveOnce(resolutionCache, cacheKey, cacheHits, cacheMisses,
                () -> doResolveCompileClasspath(dependencies, managedDependencies));
    }

    /** The outcome of one resolution: only a resolution that did not fail is cached. */
    private record Attempt(List<ResolvedArtifact> artifacts, boolean cacheable) {
    }

    /**
     * One resolution per key: the thread that registers the key's future resolves, the others asking for the same
     * key meanwhile wait for it. Aether runs outside any map lock. A failed resolution is not cached: its entry is
     * removed so a later ask retries, and the threads that were waiting resolve it themselves, as they would have
     * before, recording their own failure. Aether does not call back into these methods, so a thread never waits on
     * a key it is itself resolving.
     */
    private List<ResolvedArtifact> resolveOnce(
            ConcurrentHashMap<String, CompletableFuture<List<ResolvedArtifact>>> cache, String key,
            AtomicInteger hits, AtomicInteger misses, Supplier<Attempt> resolution) {
        CompletableFuture<List<ResolvedArtifact>> mine = new CompletableFuture<>();
        CompletableFuture<List<ResolvedArtifact>> existing = cache.putIfAbsent(key, mine);
        if (existing == null) {
            misses.incrementAndGet();
            try {
                Attempt attempt = resolution.get();
                if (attempt.cacheable()) {
                    mine.complete(attempt.artifacts());
                } else {
                    cache.remove(key, mine);
                    mine.completeExceptionally(new IllegalStateException("resolution failed: " + key));
                }
                return attempt.artifacts();
            } catch (Throwable t) {
                cache.remove(key, mine);
                mine.completeExceptionally(t);
                throw t;
            }
        }
        try {
            List<ResolvedArtifact> resolved = existing.get();
            hits.incrementAndGet();
            return resolved;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the resolution of " + key, e);
        } catch (ExecutionException e) {
            misses.incrementAndGet();
            return resolution.get().artifacts();
        }
    }

    private Attempt doResolveCompileClasspath(
            List<org.apache.maven.model.Dependency> dependencies,
            List<org.apache.maven.model.Dependency> managedDependencies) {
        List<Dependency> aetherManagedDeps = getAetherManagedDeps(managedDependencies);

        CollectRequest collectRequest = new CollectRequest();

        for (org.apache.maven.model.Dependency dep : dependencies) {
            String scope = dep.getScope() != null ? dep.getScope() : "compile";
            if (!"test".equals(scope)) {
                collectRequest.addDependency(toAetherDep(dep));
            }
        }

        collectRequest.setManagedDependencies(aetherManagedDeps);
        collectRequest.setRepositories(remoteRepos);

        DependencyRequest depRequest = new DependencyRequest(collectRequest,
                DependencyFilterUtils.classpathFilter(JavaScopes.COMPILE, JavaScopes.RUNTIME));

        try {
            DependencyResult result = repoSystem.resolveDependencies(session, depRequest);
            return new Attempt(toResolvedArtifacts(result), true);
        } catch (DependencyResolutionException e) {
            recordFailure("compile dependencies", e);
            DependencyResult result = e.getResult();
            return new Attempt(result != null ? toResolvedArtifacts(result) : List.of(), false);
        }
    }

    public List<ResolvedArtifact> resolveTestClasspath(
            List<org.apache.maven.model.Dependency> dependencies,
            List<org.apache.maven.model.Dependency> managedDependencies) {

        if (dependencies.isEmpty()) return List.of();

        String cacheKey = computeResolutionKey("test", dependencies, managedDependencies);
        return resolveOnce(testDepCache, cacheKey, testDepCacheHits, testDepCacheMisses,
                () -> doResolveTestClasspath(dependencies, managedDependencies));
    }

    private Attempt doResolveTestClasspath(
            List<org.apache.maven.model.Dependency> dependencies,
            List<org.apache.maven.model.Dependency> managedDependencies) {
        List<Dependency> aetherManagedDeps = getAetherManagedDeps(managedDependencies);

        CollectRequest collectRequest = new CollectRequest();
        for (org.apache.maven.model.Dependency dep : dependencies) {
            collectRequest.addDependency(toAetherDep(dep));
        }
        collectRequest.setManagedDependencies(aetherManagedDeps);
        collectRequest.setRepositories(remoteRepos);

        DependencyRequest depRequest = new DependencyRequest(collectRequest,
                DependencyFilterUtils.classpathFilter(JavaScopes.COMPILE, JavaScopes.RUNTIME,
                        JavaScopes.TEST));

        try {
            DependencyResult result = repoSystem.resolveDependencies(session, depRequest);
            return new Attempt(toResolvedArtifacts(result), true);
        } catch (DependencyResolutionException e) {
            recordFailure("test dependencies", e);
            DependencyResult result = e.getResult();
            return new Attempt(result != null ? toResolvedArtifacts(result) : List.of(), false);
        }
    }

    private List<ResolvedArtifact> toResolvedArtifacts(DependencyResult result) {
        return result.getArtifactResults().stream()
                .filter(ArtifactResult::isResolved)
                .filter(ar -> "jar".equals(ar.getArtifact().getExtension()))
                .map(ar -> new ResolvedArtifact(
                        ar.getArtifact().getGroupId(),
                        ar.getArtifact().getArtifactId(),
                        ar.getArtifact().getVersion(),
                        ar.getArtifact().getFile().getAbsolutePath()))
                .toList();
    }

    /** A resolver lives for one generation: what it resolved without a problem is not asked of Aether again. */
    private final ConcurrentHashMap<String, List<String>> processorPathCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Path> pomCache = new ConcurrentHashMap<>();

    /** Observes what Aether does, such as the artifacts it is asked to resolve (a test hook). */
    public void setRepositoryListener(org.eclipse.aether.RepositoryListener listener) {
        session.setRepositoryListener(listener);
    }

    /**
     * The jars of an artifact and its dependencies. Without managed dependencies the answer only depends on the
     * coordinates, so a complete one is kept for the later asks of the same generation; one with a problem is not,
     * so that the problem is recorded (and the resolution retried) each time.
     */
    public List<String> resolveAnnotationProcessorPath(String groupId, String artifactId, String version,
                                                        List<org.apache.maven.model.Dependency> managedDependencies) {
        String key = managedDependencies == null ? groupId + ":" + artifactId + ":" + version : null;
        if (key != null) {
            List<String> cached = processorPathCache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        return resolveAnnotationProcessorPath(key, groupId, artifactId, version, managedDependencies);
    }

    private List<String> resolveAnnotationProcessorPath(String cacheKey, String groupId, String artifactId,
                                                        String version,
                                                        List<org.apache.maven.model.Dependency> managedDependencies) {
        CollectRequest collectRequest = new CollectRequest();
        collectRequest.setRoot(new Dependency(
                new DefaultArtifact(groupId, artifactId, "jar", version), "compile"));
        collectRequest.setRepositories(remoteRepos);

        if (managedDependencies != null) {
            for (org.apache.maven.model.Dependency dep : managedDependencies) {
                if (!"import".equals(dep.getScope()) && dep.getVersion() != null
                        && !reactorGAs.contains(dep.getGroupId() + ":" + dep.getArtifactId())) {
                    collectRequest.addManagedDependency(toAetherDep(dep));
                }
            }
        }

        DependencyRequest depRequest = new DependencyRequest(collectRequest, null);

        try {
            DependencyResult result = repoSystem.resolveDependencies(session, depRequest);
            List<String> resolved = result.getArtifactResults().stream()
                    .filter(ArtifactResult::isResolved)
                    .map(ar -> ar.getArtifact().getFile().getAbsolutePath())
                    .toList();
            if (cacheKey != null && !resolved.isEmpty()) {
                processorPathCache.put(cacheKey, resolved);
            }
            return resolved;
        } catch (DependencyResolutionException e) {
            recordFailure("annotation processor " + groupId + ":" + artifactId + ":" + version, e);
            DependencyResult result = e.getResult();
            if (result != null) {
                return result.getArtifactResults().stream()
                        .filter(ArtifactResult::isResolved)
                        .map(ar -> ar.getArtifact().getFile().getAbsolutePath())
                        .toList();
            }
            return List.of();
        }
    }

    public Path resolvePom(String groupId, String artifactId, String version) {
        String key = groupId + ":" + artifactId + ":" + version;
        Path cached = pomCache.get(key);
        if (cached != null) {
            return cached;
        }
        Artifact artifact = new DefaultArtifact(groupId, artifactId, "pom", version);
        ArtifactRequest request = new ArtifactRequest(artifact, remoteRepos, null);
        try {
            ArtifactResult result = repoSystem.resolveArtifact(session, request);
            if (result.isResolved()) {
                Path pom = result.getArtifact().getFile().toPath();
                pomCache.put(key, pom);
                return pom;
            }
        } catch (ArtifactResolutionException e) {
            // fall through
        }
        return null;
    }

    /**
     * Resolves an artifact that qraven goes on to execute (protoc, protoc plugins). A checksum that is
     * published but does not match fails the build; if the repository publishes no checksum at all we only
     * warn, as Maven does. Normal dependency resolution is unaffected.
     */
    public Path resolveClassifiedArtifact(String groupId, String artifactId, String version,
                                           String classifier, String extension) {
        Artifact artifact = new DefaultArtifact(groupId, artifactId, classifier, extension, version);
        ArtifactRequest request = new ArtifactRequest(artifact, remoteRepos, null);
        try {
            DefaultRepositorySystemSession strict = new DefaultRepositorySystemSession(session);
            strict.setChecksumPolicy(RepositoryPolicy.CHECKSUM_POLICY_FAIL);
            ArtifactResult result;
            try {
                result = repoSystem.resolveArtifact(strict, request);
            } catch (ArtifactResolutionException e) {
                if (hasChecksumFailure(e, true) || !hasChecksumFailure(e, false)) {
                    throw e;
                }
                // the policy "fail" also rejects artifacts without any published checksum: keep warn for those
                warn("WARNING: No checksum published for " + artifact + ", it could not be verified");
                result = repoSystem.resolveArtifact(session, request);
            }
            if (result.isResolved()) {
                return result.getArtifact().getFile().toPath();
            }
        } catch (ArtifactResolutionException e) {
            if (hasChecksumFailure(e, true)) {
                throw new IllegalStateException("Checksum mismatch for " + artifact
                        + ", refusing to use the download: " + e.getMessage(), e);
            }
            warn("WARNING: Could not resolve " + groupId + ":" + artifactId + ":" + version
                    + ":" + classifier + ":" + extension + ": " + e.getMessage());
        }
        return null;
    }

    /** Whether e carries a ChecksumFailureException; with mismatchOnly, one where a checksum was published. */
    private static boolean hasChecksumFailure(Throwable e, boolean mismatchOnly) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            for (Throwable s : t.getSuppressed()) {
                if (hasChecksumFailure(s, mismatchOnly)) {
                    return true;
                }
            }
            if (t instanceof ChecksumFailureException c && (!mismatchOnly || c.getExpected() != null && !c.getExpected().isEmpty())) {
                return true;
            }
        }
        return false;
    }

    public String resolveArtifactPath(String groupId, String artifactId, String version) {
        return resolveArtifactPath(groupId, artifactId, version, "jar");
    }

    /** The installed file with the given extension ("jar", or "pom" for pom-packaged modules), or null. */
    public String resolveArtifactPath(String groupId, String artifactId, String version, String extension) {
        String path = expectedArtifactPath(groupId, artifactId, version, extension);
        if (new java.io.File(path).exists()) {
            return path;
        }
        return null;
    }

    public String expectedArtifactPath(String groupId, String artifactId, String version) {
        return expectedArtifactPath(groupId, artifactId, version, "jar");
    }

    public String expectedArtifactPath(String groupId, String artifactId, String version, String extension) {
        return localRepoPath
                .resolve(groupId.replace('.', '/'))
                .resolve(artifactId)
                .resolve(version)
                .resolve(artifactId + "-" + version + "." + extension)
                .toAbsolutePath().toString();
    }

    private Dependency toAetherDep(org.apache.maven.model.Dependency mavenDep) {
        String version = mavenDep.getVersion() != null ? mavenDep.getVersion() : "";
        String classifier = mavenDep.getClassifier() != null ? mavenDep.getClassifier() : "";
        String extension = mavenDep.getType() != null ? mavenDep.getType() : "jar";
        if ("test-jar".equals(extension)) {
            extension = "jar";
            if (classifier.isEmpty()) {
                classifier = "tests";
            }
        }
        DefaultArtifact artifact = new DefaultArtifact(
                mavenDep.getGroupId(),
                mavenDep.getArtifactId(),
                classifier,
                extension,
                version);

        String scope = mavenDep.getScope() != null ? mavenDep.getScope() : "compile";
        Dependency dep = new Dependency(artifact, scope);

        if (mavenDep.getExclusions() != null && !mavenDep.getExclusions().isEmpty()) {
            Collection<Exclusion> exclusions = mavenDep.getExclusions().stream()
                    .map(e -> new Exclusion(
                            e.getGroupId() != null ? e.getGroupId() : "*",
                            e.getArtifactId() != null ? e.getArtifactId() : "*",
                            "*", "*"))
                    .toList();
            dep = dep.setExclusions(exclusions);
        }

        return dep;
    }

    private static class ReactorWorkspaceReader implements WorkspaceReader {
        private final Set<String> reactorGAs;
        private final Path localRepoPath;
        private final WorkspaceRepository repository = new WorkspaceRepository("reactor");

        ReactorWorkspaceReader(Set<String> reactorGAs, Path localRepoPath) {
            this.reactorGAs = reactorGAs;
            this.localRepoPath = localRepoPath;
        }

        @Override
        public WorkspaceRepository getRepository() {
            return repository;
        }

        @Override
        public File findArtifact(Artifact artifact) {
            String ga = artifact.getGroupId() + ":" + artifact.getArtifactId();
            if (!reactorGAs.contains(ga)) return null;

            String classifier = artifact.getClassifier();
            String fileName = artifact.getArtifactId() + "-" + artifact.getVersion()
                    + (classifier != null && !classifier.isEmpty() ? "-" + classifier : "")
                    + "." + artifact.getExtension();
            Path path = localRepoPath
                    .resolve(artifact.getGroupId().replace('.', '/'))
                    .resolve(artifact.getArtifactId())
                    .resolve(artifact.getVersion())
                    .resolve(fileName);
            File file = path.toFile();
            return file.exists() ? file : null;
        }

        @Override
        public List<String> findVersions(Artifact artifact) {
            String ga = artifact.getGroupId() + ":" + artifact.getArtifactId();
            if (!reactorGAs.contains(ga)) return List.of();
            return List.of(artifact.getVersion());
        }
    }
}
