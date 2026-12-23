package io.github.fromage.qraven.hardcoded;

import org.apache.maven.model.Dependency;
import org.apache.maven.model.Parent;
import org.apache.maven.model.Repository;
import org.apache.maven.model.building.FileModelSource;
import org.apache.maven.model.building.ModelSource;
import org.apache.maven.model.resolution.InvalidRepositoryException;
import org.apache.maven.model.resolution.ModelResolver;
import org.apache.maven.model.resolution.UnresolvableModelException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

public class LocalRepoModelResolver implements ModelResolver {

    private final Path localRepoDir;
    private final DependencyResolver resolver;
    /** Keyed by {@code g:a:v}, or by {@code g:a} (any version) when the reactor pom's version is not a literal. */
    private final Map<String, Path> reactorPoms;
    private final Consumer<Path> onResolved;
    private final Function<Path, ModelSource> sourceFactory;

    public LocalRepoModelResolver(Path localRepoDir, DependencyResolver resolver) {
        this(localRepoDir, resolver, Map.of());
    }

    public LocalRepoModelResolver(Path localRepoDir, DependencyResolver resolver,
                                   Map<String, Path> reactorPoms) {
        this(localRepoDir, resolver, reactorPoms, null);
    }

    /** {@code onResolved} is told about every pom file this resolver hands out (parents, imported BOMs). */
    public LocalRepoModelResolver(Path localRepoDir, DependencyResolver resolver,
                                   Map<String, Path> reactorPoms, Consumer<Path> onResolved) {
        this(localRepoDir, resolver, reactorPoms, onResolved, pom -> new FileModelSource(pom.toFile()));
    }

    /** {@code sourceFactory} makes the source the builder reads a resolved pom from. */
    public LocalRepoModelResolver(Path localRepoDir, DependencyResolver resolver,
                                   Map<String, Path> reactorPoms, Consumer<Path> onResolved,
                                   Function<Path, ModelSource> sourceFactory) {
        this.sourceFactory = sourceFactory;
        this.localRepoDir = localRepoDir;
        this.resolver = resolver;
        this.reactorPoms = reactorPoms;
        this.onResolved = onResolved;
    }

    private ModelSource source(Path pom) {
        if (onResolved != null) {
            onResolved.accept(pom);
        }
        return sourceFactory.apply(pom);
    }

    @Override
    public ModelSource resolveModel(String groupId, String artifactId, String version)
            throws UnresolvableModelException {
        String ga = groupId + ":" + artifactId;
        Path reactorPom = reactorPoms.get(ga + ":" + version);
        if (reactorPom == null) {
            reactorPom = reactorPoms.get(ga);
        }
        if (reactorPom != null && Files.exists(reactorPom)) {
            return source(reactorPom);
        }
        Path pomPath = localRepoDir
                .resolve(groupId.replace('.', '/'))
                .resolve(artifactId)
                .resolve(version)
                .resolve(artifactId + "-" + version + ".pom");
        if (Files.exists(pomPath)) {
            return source(pomPath);
        }
        if (resolver != null) {
            Path downloaded = resolver.resolvePom(groupId, artifactId, version);
            if (downloaded != null) {
                return source(downloaded);
            }
        }
        throw new UnresolvableModelException(
                "Cannot find " + groupId + ":" + artifactId + ":" + version + " in " + localRepoDir,
                groupId, artifactId, version);
    }

    @Override
    public ModelSource resolveModel(Parent parent) throws UnresolvableModelException {
        return resolveModel(parent.getGroupId(), parent.getArtifactId(), parent.getVersion());
    }

    @Override
    public ModelSource resolveModel(Dependency dependency) throws UnresolvableModelException {
        return resolveModel(dependency.getGroupId(), dependency.getArtifactId(), dependency.getVersion());
    }

    @Override
    public void addRepository(Repository repository) throws InvalidRepositoryException {
    }

    @Override
    public void addRepository(Repository repository, boolean replace) throws InvalidRepositoryException {
    }

    @Override
    public ModelResolver newCopy() {
        return new LocalRepoModelResolver(localRepoDir, resolver, reactorPoms, onResolved, sourceFactory);
    }
}
