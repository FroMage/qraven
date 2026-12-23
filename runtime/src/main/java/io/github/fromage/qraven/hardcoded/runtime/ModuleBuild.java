package io.github.fromage.qraven.hardcoded.runtime;

import io.github.fromage.qraven.hardcoded.LocalRepository;
import io.github.fromage.qraven.hardcoded.ClasspathKeys;
import io.github.fromage.qraven.hardcoded.ModuleInputs;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

public abstract class ModuleBuild {

    public record ShadeExecution(String id, boolean attached, String classifier,
            List<String> includeArtifacts, List<ShadeFilter> filters, String mainClass) {}
    public record ShadeFilter(String artifact, List<String> excludes) {}
    public record JarExecution(String id, String classifier, String classesDirectory,
            List<String> includes, List<String> excludes, boolean skipIfEmpty) {}

    private static final String HOME = System.getProperty("user.home");

    protected final BuildRuntime runtime;
    private volatile CompletableFuture<Void> buildFuture;
    private final CompletableFuture<Void> mainBuildDone = new CompletableFuture<>();
    protected volatile boolean mainBuildSucceeded;
    private List<ModuleBuild> dependencies = List.of();
    private List<ModuleBuild> testDependencies = List.of();
    private List<ModuleBuild> buildOrderDependencies = List.of();
    private List<ModuleBuild> testJarDependencies = List.of();
    private ProgressDisplay progress;
    private BuildStats stats;
    private ConcurrentHashMap<Long, Integer> threadIndices;
    private AtomicInteger threadIndexCounter;
    private int maxThreadIndex;
    private boolean incremental;
    private List<String> resolvedClasspath;
    private Set<String> resolvedOptionalClasspath;
    private List<String> resolvedAnnotationProcessorPaths;
    private List<String> resolvedTestAnnotationProcessorPaths;
    private volatile List<String> mainBuildClasspath;
    private volatile Set<String> mainBuildAdded;
    private volatile boolean mainBuildSkipFormat;

    protected ModuleBuild(BuildRuntime runtime) {
        this.runtime = runtime;
    }

    static String resolvePath(String path) {
        if (path.startsWith("$HOME/")) {
            return HOME + path.substring(5);
        }
        return LocalRepository.resolve(path);
    }

    static List<String> resolvePaths(List<String> paths) {
        return paths.stream().map(ModuleBuild::resolvePath).toList();
    }

    public List<String> resolvedClasspath() {
        if (resolvedClasspath == null) {
            List<String> cp = new ArrayList<>(resolvePaths(compileClasspath()));
            cp.addAll(resolvePaths(optionalCompileClasspath()));
            resolvedClasspath = cp;
        }
        return resolvedClasspath;
    }

    public Set<String> resolvedOptionalClasspathEntries() {
        if (resolvedOptionalClasspath == null) {
            resolvedOptionalClasspath = new HashSet<>(resolvePaths(optionalCompileClasspath()));
        }
        return resolvedOptionalClasspath;
    }

    public List<String> resolvedTestAnnotationProcessorPaths() {
        if (resolvedTestAnnotationProcessorPaths == null) {
            resolvedTestAnnotationProcessorPaths = resolvePaths(testAnnotationProcessorPaths());
        }
        return resolvedTestAnnotationProcessorPaths;
    }

    public List<String> resolvedAnnotationProcessorPaths() {
        if (resolvedAnnotationProcessorPaths == null) {
            resolvedAnnotationProcessorPaths = resolvePaths(annotationProcessorPaths());
        }
        return resolvedAnnotationProcessorPaths;
    }

    public abstract String groupId();
    public abstract String artifactId();

    private String key;

    /**
     * The identity of this module in the reactor, {@code groupId:artifactId}: the artifactId alone is not unique, so
     * the module dependency ids, the build order and the rebuild set are all keyed by this.
     */
    public String key() {
        String k = key;
        if (k == null) {
            key = k = groupId() + ":" + artifactId();
        }
        return k;
    }
    public abstract String version();
    public abstract String packaging();
    public abstract Path baseDir();
    public abstract boolean hasJavaSources();
    public abstract boolean hasKotlinSources();
    public abstract boolean hasProtobufSources();
    public abstract boolean protobufUsesGrpc();
    public abstract boolean protobufUsesMutiny();
    public boolean hasTestJavaSources() { return false; }
    public boolean hasTestKotlinSources() { return false; }
    public boolean hasTestProtobufSources() { return false; }
    public boolean hasGenerateCodeTestsGoal() { return false; }
    public List<String> testCompileClasspath() { return List.of(); }
    public List<String> testModuleDependencyIds() { return List.of(); }
    public List<String> testJarModuleDependencyIds() { return List.of(); }
    /** Reactor modules to build first that are not on any classpath (dependencies of type pom). */
    public List<String> buildOrderModuleDependencyIds() { return List.of(); }
    public boolean hasAntlrSources() { return false; }
    public boolean antlrVisitor() { return false; }
    public List<String> kotlinCompilerPlugins() { return List.of(); }
    public List<String> kotlinPluginOptions() { return List.of(); }
    /** The Kotlin version the project builds with (the kotlin-maven-plugin's), or null. */
    public String kotlinVersion() { return null; }
    /** The kotlin-maven-plugin's explicit {@code languageVersion}, or null. */
    public String kotlinLanguageVersion() { return null; }
    /** The kotlin-maven-plugin's explicit {@code apiVersion}, or null. */
    public String kotlinApiVersion() { return null; }
    public abstract String[][] resourceDirs();
    public abstract Map<String, String> filterProperties();
    public abstract boolean needsJandexIndex();
    public abstract Map<String, String> manifestEntries();
    public abstract List<String> compileClasspath();
    public abstract List<String> optionalCompileClasspath();
    public abstract List<String> annotationProcessorPaths();
    public abstract boolean isApCacheable();
    public abstract List<String> testAnnotationProcessorPaths();
    public abstract boolean isTestApCacheable();
    public abstract List<String> compilerArgs();
    /** The compiler arguments for the test sources, which can differ from the main ones (see the compiler plugin's executions). */
    public List<String> testCompilerArgs() { return compilerArgs(); }
    /** The {@link #key() keys} of the reactor modules this one depends on (as do the other {@code *ModuleDependencyIds}). */
    public abstract List<String> moduleDependencyIds();
    public abstract List<String> optionalModuleDependencyIds();
    public abstract boolean hasExtensionPlugin();
    /** Whether the project declares impsort-maven-plugin; imports are only sorted when it does. */
    public boolean hasImpsortPlugin() { return false; }
    /** Whether the project declares spotless-maven-plugin; Kotlin sources are only formatted when it does. */
    public boolean hasSpotlessPlugin() { return false; }
    /** Whether the project declares maven-enforcer-plugin; banned dependencies are only checked when it does. */
    public boolean hasEnforcerPlugin() { return false; }
    public abstract String extensionValidationSkipWhen();
    public abstract Map<String, String> extensionDescriptorProperties();
    public abstract String extensionProjectName();
    public abstract String extensionProjectDescription();
    public abstract String extensionScmUrl();
    public abstract String extensionMinimumJavaVersion();
    public abstract List<String> extensionModelDeps();
    public abstract List<String> extensionReactorGAs();
    public abstract List<String> extensionParentFirstArtifacts();
    public abstract List<String> extensionRunnerParentFirstArtifacts();
    public abstract List<String> extensionExcludedArtifacts();
    public abstract List<String> extensionLesserPriorityArtifacts();
    /** The extension-descriptor goal's {@code conditionalDependencies}. */
    public List<String> extensionConditionalDependencies() { return List.of(); }
    /** The extension-descriptor goal's {@code conditionalDevDependencies}. */
    public List<String> extensionConditionalDevDependencies() { return List.of(); }
    /** The extension-descriptor goal's {@code dependencyCondition}. */
    public List<String> extensionDependencyCondition() { return List.of(); }
    public abstract List<String> extensionProvidesCapabilities();
    public abstract List<String> extensionRequiresCapabilities();
    public abstract boolean hasQuarkusBuildPlugin();
    public abstract String quarkusBuildSkipWhen();
    public abstract boolean hasGenerateCodeGoal();
    public abstract boolean hasCodeGenProviders();
    public abstract boolean hasSisuPlugin();
    /** module-services-plugin:generate executions: {id, classesDirectory, outputDirectory, skip, excludes}. */
    public String[][] moduleServicesExecutions() { return new String[0][]; }
    /** maven-jar-plugin:test-jar is bound: the test classes are packaged and installed as the tests jar. */
    public boolean hasTestJarGoal() { return false; }
    /** maven-resources-plugin:copy-resources executions: rows of {id, outputDirectory}, then one per resource. */
    public String[][][] copyResourcesExecutions() { return new String[0][][]; }
    public abstract String generateCodeSkipWhen();
    public abstract Map<String, String> quarkusBuildProperties();
    public abstract List<String> deploymentClasspath();
    public abstract List<String> runtimeExtensionArtifacts();
    public abstract Map<String, String> extensionDevProperties();
    public abstract String protocVersion();
    /** The protoc version this module's protobuf plugin is configured with, or null. */
    public String protobufProtocVersion() { return null; }
    /** The protoc-gen-grpc-java version this module's protobuf plugin is configured with, or null. */
    public String protobufGrpcPluginVersion() { return null; }
    public abstract String grpcVersion();
    public abstract String quarkusGrpcVersion();
    public abstract Map<String, String> allReactorExtensionDeployments();
    public abstract String pluginName();
    public abstract String pluginDescription();
    public abstract String pluginMavenPrerequisite();
    public List<ShadeExecution> shadeExecutions() { return List.of(); }
    /** Extra maven-jar-plugin:jar executions with a classifier. */
    public List<JarExecution> jarExecutions() { return List.of(); }
    /** exec-maven-plugin:java executions bound to generate-sources. */
    public List<SourceGenerator> sourceGenerators() { return List.of(); }
    /** Classpath of the source generators' plugin dependencies. */
    public List<String> generatorClasspath() { return List.of(); }
    /** build-helper-maven-plugin:add-source roots, possibly with ${project.build.directory} or ${project.basedir}. */
    public List<String> addedSourceDirs() { return List.of(); }

    public record SourceGenerator(String mainClass, List<String> arguments, String skipWhen) {}
    /** quarkus-platform-bom-maven-plugin:platform-properties: file under target/classes to publish, or null. */
    public String platformPropertiesFileName() { return null; }
    /** quarkus-platform-bom-maven-plugin:generate-platform-descriptor: its settings, empty if the module has none. */
    public Map<String, String> platformDescriptor() { return Map.of(); }
    /** quarkus-platform-bom-maven-plugin:flatten-platform-bom: flattened POM to install instead of pom.xml, or null. */
    public String flattenedPomFile() { return null; }

    public void setDependencies(List<ModuleBuild> dependencies) {
        this.dependencies = dependencies;
    }

    public List<ModuleBuild> getDependencies() {
        return dependencies;
    }

    public void setTestDependencies(List<ModuleBuild> testDependencies) {
        this.testDependencies = testDependencies;
    }

    /** Modules to build first that contribute nothing to any classpath (see {@link #buildOrderModuleDependencyIds()}). */
    public void setBuildOrderDependencies(List<ModuleBuild> buildOrderDependencies) {
        this.buildOrderDependencies = buildOrderDependencies;
    }

    /** Whether the test compilation has to wait for other reactor modules, so it can't be part of the main build. */
    private boolean hasTestOrdering() {
        return !testDependencies.isEmpty() || !testJarDependencies.isEmpty() || !buildOrderDependencies.isEmpty();
    }

    public List<ModuleBuild> getBuildOrderDependencies() {
        return buildOrderDependencies;
    }

    public List<ModuleBuild> getTestDependencies() {
        return testDependencies;
    }

    public void setTestJarDependencies(List<ModuleBuild> testJarDependencies) {
        this.testJarDependencies = testJarDependencies;
    }

    public List<ModuleBuild> getTestJarDependencies() {
        return testJarDependencies;
    }

    public void setProgress(ProgressDisplay progress, BuildStats stats,
                           ConcurrentHashMap<Long, Integer> threadIndices,
                           AtomicInteger threadIndexCounter, int maxThreadIndex,
                           boolean incremental) {
        this.progress = progress;
        this.stats = stats;
        this.threadIndices = threadIndices;
        this.threadIndexCounter = threadIndexCounter;
        this.maxThreadIndex = maxThreadIndex;
        this.incremental = incremental;
    }

    private volatile long buildScheduledAt;
    private volatile boolean buildSucceeded = false;
    private volatile boolean skippedIncremental = false;
    private volatile String failureMessage;

    public boolean didSucceed() {
        return buildSucceeded;
    }

    public boolean wasSkippedIncremental() {
        return skippedIncremental;
    }

    public String getFailureMessage() {
        return failureMessage;
    }

    /**
     * Records why this module failed when nothing else did: an exception that escaped the build before it could
     * set a failure message (the module is still counted as failed, but would otherwise be reported without a
     * reason). A message already set is kept.
     */
    public void recordFailureIfAbsent(Throwable thrown) {
        if (failureMessage != null) {
            return;
        }
        Throwable cause = thrown;
        while ((cause instanceof java.util.concurrent.CompletionException
                || cause instanceof java.util.concurrent.ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        StringBuilder msg = new StringBuilder("[" + artifactId() + "] FAILED: " + cause);
        for (Throwable c = cause.getCause(); c != null; c = c.getCause()) {
            msg.append("\n  Caused by: ").append(c.getClass().getName()).append(": ").append(c.getMessage());
        }
        failureMessage = msg.toString();
    }

    public void markPreBuilt() {
        buildSucceeded = true;
        mainBuildSucceeded = true;
        skippedIncremental = true;
        mainBuildDone.complete(null);
        buildFuture = CompletableFuture.completedFuture(null);
    }

    public void buildDirect() {
        buildScheduledAt = System.currentTimeMillis();
        try {
            doBuild();
            if (hasTestOrdering()) {
                doTestCompilation();
            }
        } catch (RuntimeException e) {
            if (failureMessage == null) {
                throw e;
            }
        }
    }

    public synchronized CompletableFuture<Void> buildAsync(ExecutorService executor) {
        if (buildFuture != null) {
            return buildFuture;
        }
        // Set buildFuture BEFORE recursing to prevent StackOverflow from dependency cycles
        // (Java synchronized is re-entrant, so without this, a cycle re-enters with buildFuture still null)
        CompletableFuture<Void> result = new CompletableFuture<>();
        buildFuture = result;

        CompletableFuture<?>[] depFutures = dependencies.stream()
                .map(dep -> {
                    dep.buildAsync(executor);
                    return dep.mainBuildDone;
                })
                .toArray(CompletableFuture[]::new);
        buildScheduledAt = System.currentTimeMillis();
        CompletableFuture<Void> mainBuild = CompletableFuture.allOf(depFutures)
                .handleAsync((v, ex) -> { doBuild(); return null; }, executor);
        if (hasTestOrdering()) {
            List<CompletableFuture<?>> testWaits = new ArrayList<>();
            testWaits.add(mainBuild);
            for (ModuleBuild td : testDependencies) {
                testWaits.add(td.mainBuildDone);
                td.buildAsync(executor);
            }
            for (ModuleBuild bd : buildOrderDependencies) {
                testWaits.add(bd.mainBuildDone);
                bd.buildAsync(executor);
            }
            for (ModuleBuild tjd : testJarDependencies) {
                CompletableFuture<Void> tjdFuture = tjd.buildAsync(executor);
                testWaits.add(tjdFuture);
            }
            CompletableFuture.allOf(testWaits.toArray(CompletableFuture[]::new))
                    .handleAsync((v, ex) -> { doTestCompilation(); return null; }, executor)
                    .whenComplete((v, ex) -> {
                        if (ex != null) result.completeExceptionally(ex);
                        else result.complete(null);
                    });
        } else {
            mainBuild.whenComplete((v, ex) -> {
                if (ex != null) result.completeExceptionally(ex);
                else result.complete(null);
            });
        }
        return result;
    }

    private int getThreadIndex() {
        if (threadIndices == null) return 0;
        return threadIndices.computeIfAbsent(Thread.currentThread().getId(),
                k -> threadIndexCounter.getAndIncrement() % maxThreadIndex);
    }

    private int countSources() {
        Path src = sourceDir();
        if (!Files.isDirectory(src)) return 0;
        try (var stream = Files.walk(src)) {
            return (int) stream
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.getFileName().toString().equals("module-info.java"))
                    .count();
        } catch (IOException e) {
            return 0;
        }
    }

    protected void doBuild() {
        long start = System.currentTimeMillis();
        System.err.println("[timing] [" + artifactId() + "] doBuild started at T+" + (start - buildScheduledAt) + "ms after scheduling");

        List<String> failedDeps = new ArrayList<>();
        for (ModuleBuild dep : dependencies) {
            if (!dep.mainBuildSucceeded) {
                failedDeps.add(dep.artifactId());
            }
        }

        int threadIdx = getThreadIndex();

        if (!failedDeps.isEmpty()) {
            failureMessage = "[" + artifactId() + "] SKIPPED: dependency failed: " + String.join(", ", failedDeps);
            if (progress != null) {
                progress.moduleStarted(threadIdx, artifactId(), "skipped", 0);
                progress.moduleCompleted(threadIdx, artifactId(), false);
            }
            mainBuildDone.complete(null);
            return;
        }

        try {
            if ("pom".equals(packaging())) {
                if (incremental && isUpToDate()) {
                    skippedIncremental = true;
                    buildSucceeded = true;
                    mainBuildSucceeded = true;
                    mainBuildDone.complete(null);
                    if (progress != null) {
                        progress.moduleStarted(threadIdx, artifactId(), "up-to-date", 0);
                        progress.moduleCompleted(threadIdx, artifactId(), true);
                    }
                    return;
                }
                if (progress != null) progress.moduleStarted(threadIdx, artifactId(), "pom", 0);
                clearBuildData();
                long t = System.currentTimeMillis();
                runtime.install(null, pomToInstall(), groupId(), artifactId(), version(), packaging());
                if (platformPropertiesFileName() != null) {
                    installPlatformProperties();
                }
                recordPhase("install", t);
                if (!platformDescriptor().isEmpty()) {
                    t = System.currentTimeMillis();
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "generating platform descriptor", 0);
                    installPlatformDescriptor();
                    recordPhase("platform-descriptor", t);
                }
                mainBuildSucceeded = true;
                mainBuildDone.complete(null);
                recordBuildData();
            } else {
                if (incremental && isUpToDate()) {
                    skippedIncremental = true;
                    mainBuildSucceeded = true;
                    mainBuildDone.complete(null);
                    if (hasTestOrdering()) {
                        List<String> fullClasspath = new ArrayList<>(resolvedClasspath());
                        Set<String> added = new HashSet<>();
                        addReactorJars(this, fullClasspath, added);
                        mainBuildClasspath = fullClasspath;
                        mainBuildAdded = added;
                        mainBuildSkipFormat = evaluateSkip("${no-format}");
                    } else {
                        buildSucceeded = true;
                    }
                    if (progress != null) {
                        progress.moduleStarted(threadIdx, artifactId(), "up-to-date", 0);
                        progress.moduleCompleted(threadIdx, artifactId(), true);
                    }
                    return;
                }

                clearBuildData();
                long prePhaseStart = System.currentTimeMillis();
                if (!incremental) {
                    runtime.clean(targetDir());
                } else {
                    // everything in there is regenerated below: what is left of a deleted or renamed source
                    // would otherwise stay in the jar and on the classpath of the modules depending on this one
                    // (the generated sources too: they are compiled with the others, so the output of
                    // a deleted .proto or .g4 would be compiled again)
                    runtime.clean(classesDir());
                    runtime.clean(targetDir().resolve("generated-sources"));
                    if (!evaluateSkip("${maven.test.skip}")) {
                        runtime.clean(testClassesDir());
                        runtime.clean(targetDir().resolve("generated-test-sources"));
                    }
                }
                long cleanElapsed = System.currentTimeMillis() - prePhaseStart;

                List<String> fullClasspath = new ArrayList<>(resolvedClasspath());
                Set<String> added = new HashSet<>();
                addReactorJars(this, fullClasspath, added);
                long cpElapsed = System.currentTimeMillis() - prePhaseStart - cleanElapsed;

                boolean skipFormat = evaluateSkip("${no-format}");

                long prePhaseTotal = System.currentTimeMillis() - prePhaseStart;
                if (prePhaseTotal > 50) {
                    System.err.println("[timing] [" + artifactId() + "] pre-phase: " + prePhaseTotal
                            + "ms (clean=" + cleanElapsed + "ms, classpath=" + cpElapsed + "ms)");
                }

                if (progress != null) progress.moduleStarted(threadIdx, artifactId(), "resources", 0);
                long t = System.currentTimeMillis();

                if (!skipFormat && hasEnforcerPlugin()) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "enforcer", 0);
                    t = System.currentTimeMillis();
                    List<String> violations = runtime.getBannedDependencyChecker().check(fullClasspath);
                    if (!violations.isEmpty()) {
                        for (String v : violations) {
                            System.err.println("WARN: [" + artifactId() + "] banned dependency: " + v);
                        }
                    }
                    recordPhase("enforcer", t);
                }

                t = System.currentTimeMillis();
                copyResources();
                recordPhase("resources", t);

                if (hasExtensionPlugin()) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "ext-descriptor", 0);
                    t = System.currentTimeMillis();
                    ExtensionDescriptorHelper.generate(
                            classesDir(), extensionDescriptorProperties(),
                            fullClasspath, extensionReactorGAs(),
                            extensionProjectName(), extensionProjectDescription(),
                            extensionScmUrl(), extensionMinimumJavaVersion(),
                            extensionModelDeps(),
                            extensionParentFirstArtifacts(),
                            extensionRunnerParentFirstArtifacts(),
                            extensionExcludedArtifacts(),
                            extensionLesserPriorityArtifacts(),
                            extensionConditionalDependencies(),
                            extensionConditionalDevDependencies(),
                            extensionDependencyCondition(),
                            extensionProvidesCapabilities(),
                            extensionRequiresCapabilities(),
                            evaluateSkip(extensionValidationSkipWhen()),
                            resolvePaths(deploymentClasspath()),
                            new HashSet<>(runtimeExtensionArtifacts()),
                            extensionDevProperties(),
                            allReactorExtensionDeployments());
                    long edElapsed = System.currentTimeMillis() - t;
                    recordPhase("ext-descriptor", t);
                    if (edElapsed > 100) {
                        System.err.println("[timing] [" + artifactId() + "] ext-descriptor: " + edElapsed + "ms");
                    }
                }

                Path generatedSourcesDir = null;
                if (hasGenerateCodeGoal() && hasCodeGenProviders()
                        && !evaluateSkip(generateCodeSkipWhen())
                        && hasCodeGenSourceFiles()) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "generate-code", 0);
                    t = System.currentTimeMillis();
                    Files.createDirectories(classesDir());
                    generatedSourcesDir = QuarkusBuildHelper.generateCode(this, dependencies);
                    long gcElapsed = System.currentTimeMillis() - t;
                    recordPhase("generate-code", t);
                    System.err.println("[timing] [" + artifactId() + "] generate-code: " + gcElapsed + "ms");
                }

                List<Path> addedSourceRoots = new ArrayList<>();
                if (!sourceGenerators().isEmpty()) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "source-generators", 0);
                    t = System.currentTimeMillis();
                    runSourceGenerators(fullClasspath);
                    recordPhase("source-generators", t);
                }
                for (String dir : addedSourceDirs()) {
                    Path root = Path.of(expandProjectPaths(dir));
                    if (Files.isDirectory(root)) addedSourceRoots.add(root);
                }

                Path generatedProtoDir = null;
                if (hasProtobufSources() && !evaluateSkip(generateCodeSkipWhen())) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "protobuf", 0);
                    t = System.currentTimeMillis();
                    generatedProtoDir = generatedProtobufDir();
                    runtime.compileProtobuf(protoSourceDir(), generatedProtoDir,
                            protobufUsesGrpc(), protobufUsesMutiny(), fullClasspath,
                            protobufProtocVersion(), protobufGrpcPluginVersion());
                    recordPhase("protobuf", t);
                }

                Path generatedAntlrDir = null;
                if (hasAntlrSources()) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "antlr", 0);
                    t = System.currentTimeMillis();
                    generatedAntlrDir = generatedAntlrDir();
                    runtime.compileAntlr(antlrSourceDir(), generatedAntlrDir, antlrVisitor());
                    recordPhase("antlr", t);
                }

                if (hasKotlinSources() && !skipFormat && hasSpotlessPlugin()) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "ktfmt", 0);
                    t = System.currentTimeMillis();
                    runtime.getCodeStyleHelper().formatKotlinFiles(
                            formatCacheFile("kotlin-main"), kotlinSourceDir());
                    recordPhase("ktfmt", t);
                }

                if (hasKotlinSources()) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "kotlin", 0);
                    t = System.currentTimeMillis();
                    List<Path> kotlinExtraRoots = new ArrayList<>();
                    kotlinExtraRoots.addAll(addedSourceRoots);
                    if (generatedSourcesDir != null && Files.isDirectory(generatedSourcesDir)) {
                        addGeneratedSourceDirs(generatedSourcesDir, kotlinExtraRoots);
                    }
                    if (generatedProtoDir != null) {
                        Path javaDir = generatedProtoDir.resolve("java");
                        if (Files.isDirectory(javaDir)) kotlinExtraRoots.add(javaDir);
                        Path grpcDir = generatedProtoDir.resolve("grpc-java");
                        if (Files.isDirectory(grpcDir)) kotlinExtraRoots.add(grpcDir);
                        Path quarkusDir = generatedProtoDir.resolve("quarkus-grpc");
                        if (Files.isDirectory(quarkusDir)) kotlinExtraRoots.add(quarkusDir);
                    }
                    runtime.compileKotlin(kotlinSourceDir(), sourceDir(), classesDir(), fullClasspath,
                            kotlinCompilerPlugins(), kotlinPluginOptions(), kotlinLanguageArgs(),
                            kotlinExtraRoots.toArray(new Path[0]));
                    fullClasspath.add(0, classesDir().toString());
                    recordPhase("kotlin", t);
                }

                if (hasJavaSources() && !skipFormat) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "format", 0);
                    t = System.currentTimeMillis();
                    CodeStyleHelper codeStyle = runtime.getCodeStyleHelper();
                    codeStyle.formatJavaFiles(formatCacheFile("java-main"), hasImpsortPlugin(), sourceDir());
                    recordPhase("format", t);
                }

                boolean hasKotlinJava = hasKotlinSources() && hasJavaInKotlinDir();
                boolean hasGenSources = generatedSourcesDir != null && Files.isDirectory(generatedSourcesDir);
                if (hasJavaSources() || hasKotlinJava || generatedProtoDir != null
                        || generatedAntlrDir != null || hasGenSources || !addedSourceRoots.isEmpty()) {
                    List<String> apPaths = resolvedAnnotationProcessorPaths();
                    String compilePhase = apPaths.isEmpty() ? "compile" : "compile+apt";
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), compilePhase, countSources());
                    t = System.currentTimeMillis();
                    List<Path> extraDirs = new ArrayList<>();
                    if (generatedProtoDir != null) {
                        extraDirs.add(generatedProtoDir.resolve("java"));
                        extraDirs.add(generatedProtoDir.resolve("grpc-java"));
                        extraDirs.add(generatedProtoDir.resolve("quarkus-grpc"));
                    }
                    if (generatedAntlrDir != null && Files.isDirectory(generatedAntlrDir)) {
                        extraDirs.add(generatedAntlrDir);
                    }
                    if (hasGenSources) {
                        addGeneratedSourceDirs(generatedSourcesDir, extraDirs);
                    }
                    for (Path root : addedSourceRoots) {
                        if (!extraDirs.contains(root)) extraDirs.add(root);
                    }
                    if (hasKotlinJava) {
                        extraDirs.add(kotlinSourceDir());
                    }
                    runtime.compile(sourceDir(), classesDir(), targetDir().resolve("generated-sources/annotations"),
                            version(), fullClasspath,
                            apPaths, isApCacheable(), compilerArgs(),
                            extraDirs.toArray(new Path[0]));
                    recordPhase(compilePhase, t);
                }

                if (needsJandexIndex()) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "jandex", 0);
                    t = System.currentTimeMillis();
                    runtime.generateJandexIndex(classesDir());
                    recordPhase("jandex", t);
                }

                if (moduleServicesExecutions().length > 0) {
                    t = System.currentTimeMillis();
                    for (String[] e : moduleServicesExecutions()) {
                        if (evaluateSkip(e[3] != null ? e[3] : "${module.services.skip}")) continue;
                        Path classes = e[1] != null ? Path.of(expandProjectPaths(e[1])).normalize() : classesDir();
                        Path output = e[2] != null ? Path.of(expandProjectPaths(e[2])).normalize() : classesDir();
                        ModuleServices.generate(classes, output, new HashSet<>(patterns(e, 4)));
                    }
                    recordPhase("module-services", t);
                }

                if (hasSisuPlugin()) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "sisu-index", 0);
                    t = System.currentTimeMillis();
                    generateSisuIndex(sourceDir(), classesDir());
                    recordPhase("sisu-index", t);
                }

                if ("maven-plugin".equals(packaging())) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "plugin-descriptor", 0);
                    t = System.currentTimeMillis();
                    List<String> descriptorCp = new ArrayList<>(resolvedClasspath());
                    addReactorJars(this, descriptorCp, new HashSet<>());
                    MavenPluginDescriptorGenerator.generate(
                            classesDir(), groupId(), artifactId(), version(),
                            pluginName(), pluginDescription(), pluginMavenPrerequisite(), descriptorCp);
                    recordPhase("plugin-descriptor", t);
                }

                if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "jar", 0);
                t = System.currentTimeMillis();
                Files.createDirectories(classesDir());
                runtime.createJar(classesDir(), jarFile(), manifestEntries(),
                        new BuildRuntime.MavenDescriptor(groupId(), artifactId(), version(), baseDir().resolve("pom.xml")));
                recordPhase("jar", t);

                for (JarExecution jar : jarExecutions()) {
                    executeClassifierJar(jar);
                }

                List<ShadeExecution> shadeExecs = shadeExecutions();
                if (!shadeExecs.isEmpty()) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "shade", 0);
                    t = System.currentTimeMillis();
                    for (ShadeExecution shade : shadeExecs) {
                        executeShade(shade, fullClasspath);
                    }
                    recordPhase("shade", t);
                }

                if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "install", 0);
                t = System.currentTimeMillis();
                runtime.install(jarFile(), pomFile(), groupId(), artifactId(), version(), packaging());
                for (ShadeExecution shade : shadeExecs) {
                    if (shade.attached() && shade.classifier() != null) {
                        Path classifiedJar = targetDir().resolve(
                                artifactId() + "-" + version() + "-" + shade.classifier() + ".jar");
                        if (Files.exists(classifiedJar)) {
                            runtime.installClassified(classifiedJar, groupId(), artifactId(),
                                    version(), shade.classifier());
                        }
                    }
                }
                for (JarExecution jar : jarExecutions()) {
                    Path classifiedJar = classifierJarFile(jar);
                    if (Files.exists(classifiedJar)) {
                        runtime.installClassified(classifiedJar, groupId(), artifactId(),
                                version(), jar.classifier());
                    }
                }
                recordPhase("install", t);

                mainBuildSucceeded = true;
                mainBuildDone.complete(null);

                if (hasTestOrdering()) {
                    mainBuildClasspath = fullClasspath;
                    mainBuildAdded = added;
                    mainBuildSkipFormat = skipFormat;
                } else if ((hasTestJavaSources() || hasTestKotlinSources()
                        || hasTestProtobufSources() || hasGenerateCodeTestsGoal())
                        && !evaluateSkip("${maven.test.skip}")) {
                    List<String> testCp = new ArrayList<>(fullClasspath);
                    testCp.addAll(resolvePaths(testCompileClasspath()));
                    compileTests(testCp, added, skipFormat);
                }

                if (hasQuarkusBuildPlugin() && !evaluateSkip(quarkusBuildSkipWhen())) {
                    if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "quarkus-build", 0);
                    t = System.currentTimeMillis();
                    QuarkusBuildHelper.run(this, dependencies);
                    recordPhase("quarkus-build", t);
                }
                if (!hasTestOrdering()) {
                    // with test ordering, doTestCompilation records it once the tests compiled
                    recordBuildData();
                }
            }

            if (!hasTestOrdering()) {
                buildSucceeded = true;
            }
            long totalElapsed = System.currentTimeMillis() - start;
            if (totalElapsed > 500) {
                System.err.println("[timing] [" + artifactId() + "] doBuild total: " + totalElapsed + "ms");
            }
            if (!hasTestOrdering() && progress != null) {
                progress.moduleCompleted(threadIdx, artifactId(), true);
            }
        } catch (Throwable e) {
            mainBuildSucceeded = false;
            mainBuildDone.complete(null);
            long elapsed = System.currentTimeMillis() - start;
            StringBuilder msg = new StringBuilder();
            msg.append("[").append(artifactId()).append("] FAILED after ").append(elapsed).append("ms: ").append(e.getMessage());
            Throwable cause = e.getCause();
            while (cause != null) {
                msg.append("\n  Caused by: ").append(cause.getClass().getName()).append(": ").append(cause.getMessage());
                cause = cause.getCause();
            }
            Throwable root = e;
            while (root.getCause() != null) root = root.getCause();
            if (root instanceof NoClassDefFoundError || root instanceof ClassNotFoundException
                    || root instanceof NoSuchMethodError) {
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                msg.append("\n  Full stack trace:\n").append(sw);
            }
            failureMessage = msg.toString();
            if (progress != null) {
                progress.moduleCompleted(threadIdx, artifactId(), false);
            }
            throw new RuntimeException("Build failed for " + artifactId(), e);
        }
    }

    /** Protected so a test can make it fail; not meant to be overridden otherwise. */
    protected void doTestCompilation() {
        if (!mainBuildSucceeded) {
            return;
        }
        if (skippedIncremental) {
            boolean testDepsAllSkipped = true;
            for (ModuleBuild testDep : testDependencies) {
                if (!testDep.wasSkippedIncremental()) {
                    testDepsAllSkipped = false;
                    break;
                }
            }
            if (testDepsAllSkipped) {
                for (ModuleBuild testJarDep : testJarDependencies) {
                    if (!testJarDep.wasSkippedIncremental()) {
                        testDepsAllSkipped = false;
                        break;
                    }
                }
            }
            if (testDepsAllSkipped) {
                buildSucceeded = true;
                return;
            }
        }
        for (ModuleBuild testDep : testDependencies) {
            if (!testDep.mainBuildSucceeded) {
                failureMessage = "[" + artifactId() + "] FAILED: test dependency " + testDep.artifactId() + " failed";
                if (progress != null) {
                    progress.moduleCompleted(getThreadIndex(), artifactId(), false);
                }
                return;
            }
        }
        for (ModuleBuild testJarDep : testJarDependencies) {
            if (!testJarDep.buildSucceeded) {
                failureMessage = "[" + artifactId() + "] FAILED: test-jar dependency " + testJarDep.artifactId() + " failed";
                if (progress != null) {
                    progress.moduleCompleted(getThreadIndex(), artifactId(), false);
                }
                return;
            }
        }
        if (mainBuildClasspath == null) {
            // pom-packaged modules never record a main classpath: nothing to test-compile
            buildSucceeded = true;
            if (progress != null) {
                progress.moduleCompleted(getThreadIndex(), artifactId(), true);
            }
            return;
        }
        try {
            if ((hasTestJavaSources() || hasTestKotlinSources()
                    || hasTestProtobufSources() || hasGenerateCodeTestsGoal())
                    && !evaluateSkip("${maven.test.skip}")) {
                List<String> fullClasspath = mainBuildClasspath;
                Set<String> added = mainBuildAdded;
                List<String> testCp = new ArrayList<>(fullClasspath);
                testCp.addAll(resolvePaths(testCompileClasspath()));
                Set<String> testVisited = new HashSet<>(added);
                for (ModuleBuild testDep : testDependencies) {
                    if (testVisited.add(testDep.key())) {
                        if (testDep.mainBuildSucceeded && !"pom".equals(testDep.packaging())) {
                            Path jar = testDep.jarFile();
                            if (Files.exists(jar)) {
                                testCp.add(jar.toString());
                            } else {
                                Path installed = testDep.installedArtifactPath();
                                if (Files.exists(installed)) {
                                    testCp.add(installed.toString());
                                }
                            }
                        }
                        if (testDep.mainBuildSucceeded) {
                            Set<String> optionalEntries = testDep.resolvedOptionalClasspathEntries();
                            for (String cp : testDep.resolvedClasspath()) {
                                if (!testCp.contains(cp) && !optionalEntries.contains(cp)) {
                                    testCp.add(cp);
                                }
                            }
                        }
                        addReactorJarsImpl(testDep, testCp, testVisited, false);
                    }
                }
                for (ModuleBuild testJarDep : testJarDependencies) {
                    Path testClassesDir = testJarDep.testClassesDir();
                    if (Files.exists(testClassesDir)) {
                        String tcd = testClassesDir.toString();
                        if (!testCp.contains(tcd)) {
                            testCp.add(tcd);
                        }
                    }
                }
                compileTests(testCp, added, mainBuildSkipFormat);
            }
            if (!skippedIncremental) {
                // only now: a failed test compilation must not leave a fingerprint that makes the next run skip the module
                recordBuildData();
            }
            buildSucceeded = true;
            if (progress != null) {
                int threadIdx = getThreadIndex();
                progress.moduleCompleted(threadIdx, artifactId(), true);
            }
        } catch (Throwable e) {
            buildSucceeded = false;
            StringBuilder msg = new StringBuilder();
            msg.append("[").append(artifactId()).append("] FAILED (test compilation): ").append(e.getMessage());
            Throwable cause = e.getCause();
            while (cause != null) {
                msg.append("\n  Caused by: ").append(cause.getClass().getName()).append(": ").append(cause.getMessage());
                cause = cause.getCause();
            }
            Throwable root = e;
            while (root.getCause() != null) root = root.getCause();
            if (root instanceof NoClassDefFoundError || root instanceof ClassNotFoundException
                    || root instanceof NoSuchMethodError || root instanceof NullPointerException) {
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                msg.append("\n  Full stack trace:\n").append(sw);
            }
            failureMessage = msg.toString();
            if (progress != null) {
                progress.moduleCompleted(getThreadIndex(), artifactId(), false);
            }
            throw new RuntimeException("Test compilation failed for " + artifactId(), e);
        }
    }

    private void compileTests(List<String> testCp, Set<String> added, boolean skipFormat) throws Exception {
        int threadIdx = getThreadIndex();
        long t;
        testCp.add(classesDir().toString());

        List<Path> testExtraDirs = new ArrayList<>();

        Path generatedTestProtoDir = null;
        if (hasTestProtobufSources()) {
            if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "test-protobuf", 0);
            t = System.currentTimeMillis();
            generatedTestProtoDir = generatedTestProtobufDir();
            runtime.compileProtobuf(testProtoSourceDir(), generatedTestProtoDir,
                    protobufUsesGrpc(), protobufUsesMutiny(), testCp,
                    protobufProtocVersion(), protobufGrpcPluginVersion());
            Path javaDir = generatedTestProtoDir.resolve("java");
            if (Files.isDirectory(javaDir)) testExtraDirs.add(javaDir);
            Path grpcDir = generatedTestProtoDir.resolve("grpc-java");
            if (Files.isDirectory(grpcDir)) testExtraDirs.add(grpcDir);
            Path quarkusDir = generatedTestProtoDir.resolve("quarkus-grpc");
            if (Files.isDirectory(quarkusDir)) testExtraDirs.add(quarkusDir);
            recordPhase("test-protobuf", t);
        }

        Path generatedTestSourcesDir = null;
        if (hasGenerateCodeTestsGoal() && hasCodeGenProviders()
                && !evaluateSkip(generateCodeSkipWhen())
                && hasTestCodeGenSourceFiles()) {
            if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "generate-code-tests", 0);
            t = System.currentTimeMillis();
            generatedTestSourcesDir = QuarkusBuildHelper.generateCodeTests(this, dependencies);
            if (generatedTestSourcesDir != null && Files.isDirectory(generatedTestSourcesDir)) {
                addGeneratedSourceDirs(generatedTestSourcesDir, testExtraDirs);
            }
            recordPhase("generate-code-tests", t);
        }

        if (hasTestKotlinSources()) {
            if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "test-kotlin", 0);
            t = System.currentTimeMillis();
            runtime.compileKotlin(testKotlinSourceDir(), testSourceDir(), testClassesDir(), testCp,
                    kotlinCompilerPlugins(), kotlinPluginOptions(), kotlinLanguageArgs(),
                    testExtraDirs.toArray(new Path[0]));
            testCp.add(0, testClassesDir().toString());
            recordPhase("test-kotlin", t);
        }

        if (hasTestJavaSources() && !skipFormat) {
            if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "test-format", 0);
            t = System.currentTimeMillis();
            CodeStyleHelper codeStyle = runtime.getCodeStyleHelper();
            codeStyle.formatJavaFiles(formatCacheFile("java-test"), hasImpsortPlugin(), testSourceDir());
            recordPhase("test-format", t);
        }

        if (hasTestJavaSources() || !testExtraDirs.isEmpty()) {
            List<String> testApPaths = resolvedTestAnnotationProcessorPaths();
            String testCompilePhase = testApPaths.isEmpty() ? "test-compile" : "test-compile+apt";
            if (progress != null) progress.phaseChanged(threadIdx, artifactId(), testCompilePhase, 0);
            t = System.currentTimeMillis();
            runtime.compile(testSourceDir(), testClassesDir(), targetDir().resolve("generated-test-sources/test-annotations"),
                    testCp,
                    testApPaths, isTestApCacheable(), testCompilerArgs(),
                    testExtraDirs.toArray(new Path[0]));
            recordPhase(testCompilePhase, t);
        }

        if (hasTestJarGoal() && Files.isDirectory(testClassesDir())) {
            if (progress != null) progress.phaseChanged(threadIdx, artifactId(), "test-jar", 0);
            t = System.currentTimeMillis();
            Path testsJar = targetDir().resolve(artifactId() + "-" + version() + "-tests.jar");
            runtime.createJar(testClassesDir(), testsJar, manifestEntries(),
                    new BuildRuntime.MavenDescriptor(groupId(), artifactId(), version(), pomFile()));
            runtime.installClassified(testsJar, groupId(), artifactId(), version(), "tests");
            recordPhase("test-jar", t);
        }
    }

    /**
     * Where the formatter remembers which sources of this module are already formatted: under {@code target/}
     * with the other build state (so {@code clean} drops it, and it is never a source or an input of the
     * up-to-date check), one file per source tree so that nothing is shared between threads.
     */
    private Path formatCacheFile(String tree) {
        return targetDir().resolve("qraven/format-cache-" + tree + ".txt");
    }

    private List<String> kotlinLanguageArgs() {
        return BuildRuntime.kotlinLanguageArgs(kotlinVersion(), kotlinLanguageVersion(), kotlinApiVersion());
    }

    private void recordPhase(String phase, long startTime) {
        if (stats != null) {
            stats.record(phase, System.currentTimeMillis() - startTime);
        }
    }

    private void addReactorJars(ModuleBuild module, List<String> classpath, Set<String> visited) {
        addReactorJarsImpl(module, classpath, visited, true);
    }

    protected void addReactorJarsImpl(ModuleBuild module, List<String> classpath, Set<String> visited,
                                     boolean includeOwnOptional) {
        // Only walk deps declared in moduleDependencyIds (which includes optional).
        // When includeOwnOptional is false, remove optional deps so they don't
        // leak transitively. getDependencies() may also include extra deps
        // (deployment modules) for build ordering that must not leak either.
        Set<String> allowedDeps = new HashSet<>(module.moduleDependencyIds());
        if (!includeOwnOptional) {
            allowedDeps.removeAll(module.optionalModuleDependencyIds());
        }
        // A dependency may be built against another version of an artifact already on the classpath;
        // keep the first version, like Maven's nearest-wins mediation.
        Set<String> seenKeys = ClasspathKeys.keysOf(classpath);
        for (ModuleBuild dep : module.getDependencies()) {
            if (visited.contains(dep.key())) {
                continue;
            }
            if (!allowedDeps.contains(dep.key())) {
                continue;
            }
            visited.add(dep.key());
            if (dep.mainBuildSucceeded && !"pom".equals(dep.packaging())) {
                Path jar = dep.jarFile();
                if (Files.exists(jar)) {
                    classpath.add(jar.toString());
                } else {
                    Path installed = dep.installedArtifactPath();
                    if (Files.exists(installed)) {
                        classpath.add(installed.toString());
                    }
                }
            }
            if (dep.mainBuildSucceeded) {
                Set<String> optionalEntries = dep.resolvedOptionalClasspathEntries();
                for (String cp : dep.resolvedClasspath()) {
                    if (!classpath.contains(cp) && !optionalEntries.contains(cp)
                            && seenKeys.add(ClasspathKeys.of(cp))) {
                        classpath.add(cp);
                    }
                }
            }
            addReactorJarsImpl(dep, classpath, visited, false);
        }
    }

    public Path targetDir() {
        return runtime.getProjectRoot().resolve(baseDir()).resolve("target");
    }

    public Path classesDir() {
        return targetDir().resolve("classes");
    }

    public Path jarFile() {
        return targetDir().resolve(artifactId() + "-" + version() + ".jar");
    }

    public Path pomFile() {
        return runtime.getProjectRoot().resolve(baseDir()).resolve("pom.xml");
    }

    public Path sourceDir() {
        return runtime.getProjectRoot().resolve(baseDir()).resolve("src/main/java");
    }

    public Path kotlinSourceDir() {
        return runtime.getProjectRoot().resolve(baseDir()).resolve("src/main/kotlin");
    }

    public Path testSourceDir() {
        return runtime.getProjectRoot().resolve(baseDir()).resolve("src/test/java");
    }

    public Path testKotlinSourceDir() {
        return runtime.getProjectRoot().resolve(baseDir()).resolve("src/test/kotlin");
    }

    public Path testClassesDir() {
        return runtime.getProjectRoot().resolve(baseDir()).resolve("target/test-classes");
    }

    private void addGeneratedSourceDirs(Path generatedSourcesDir, List<Path> extraDirs) {
        try (var subdirs = Files.list(generatedSourcesDir)) {
            subdirs.filter(Files::isDirectory).forEach(extraDirs::add);
        } catch (IOException e) {
            // ignore
        }
    }

    private boolean hasJavaInKotlinDir() {
        Path kotlinDir = kotlinSourceDir();
        if (!Files.isDirectory(kotlinDir)) return false;
        try (var stream = Files.walk(kotlinDir)) {
            return stream.anyMatch(p -> p.toString().endsWith(".java"));
        } catch (IOException e) {
            return false;
        }
    }

    private void generateSisuIndex(Path sourceDir, Path classesDir) throws IOException {
        if (!Files.isDirectory(sourceDir)) return;
        List<String> namedClasses = new ArrayList<>();
        try (var stream = Files.walk(sourceDir)) {
            stream.filter(p -> p.toString().endsWith(".java"))
                    .forEach(p -> {
                        try {
                            String content = Files.readString(p);
                            if (content.contains("@Named")) {
                                String pkg = "";
                                for (String line : content.split("\n")) {
                                    String trimmed = line.trim();
                                    if (trimmed.startsWith("package ") && trimmed.endsWith(";")) {
                                        pkg = trimmed.substring(8, trimmed.length() - 1).trim();
                                        break;
                                    }
                                }
                                String fileName = p.getFileName().toString();
                                String className = fileName.substring(0, fileName.length() - 5);
                                String fqcn = pkg.isEmpty() ? className : pkg + "." + className;
                                namedClasses.add(fqcn);
                            }
                        } catch (IOException e) {
                            // skip
                        }
                    });
        }
        if (!namedClasses.isEmpty()) {
            java.util.Collections.sort(namedClasses);
            Path sisuDir = classesDir.resolve("META-INF/sisu");
            Files.createDirectories(sisuDir);
            Files.writeString(sisuDir.resolve("javax.inject.Named"),
                    String.join("\n", namedClasses) + "\n");
        }
    }

    /** The include or exclude patterns of a resource directory (newline separated at {@code index}), if any. */
    private static List<String> patterns(String[] resourceDir, int index) {
        if (resourceDir.length <= index || resourceDir[index] == null || resourceDir[index].isEmpty()) {
            return List.of();
        }
        return List.of(resourceDir[index].split("\n"));
    }

    /**
     * What resource filtering substitutes: the properties of the pom plus maven.build.timestamp, which Maven
     * defines once per build. It is computed here, not at generation, so it stays out of the stored data.
     */
    private Map<String, String> filteringProperties() {
        Map<String, String> properties = new HashMap<>(filterProperties());
        if (!properties.containsKey("maven.build.timestamp")) {
            properties.put("maven.build.timestamp",
                    runtime.buildTimestamp(properties.get("maven.build.timestamp.format")));
        }
        return properties;
    }

    private void copyResources() {
        for (String[] rd : resourceDirs()) {
            Path dir = runtime.getProjectRoot().resolve(baseDir()).resolve(rd[0]);
            boolean filtering = "true".equals(rd[1]);
            Path outputDir = classesDir();
            if (rd.length > 2 && rd[2] != null) {
                outputDir = classesDir().resolve(rd[2]);
            }
            List<String> includes = patterns(rd, 3);
            List<String> excludes = patterns(rd, 4);
            if (filtering) {
                runtime.copyResourcesFiltered(dir, outputDir, filteringProperties(), includes, excludes);
            } else {
                runtime.copyResources(dir, outputDir, includes, excludes);
            }
        }
        for (String[][] execution : copyResourcesExecutions()) {
            Path executionOutput = Path.of(expandProjectPaths(execution[0][1])).normalize();
            for (int i = 1; i < execution.length; i++) {
                String[] rd = execution[i];
                Path dir = Path.of(expandProjectPaths(rd[0])).normalize();
                Path outputDir = rd.length > 2 && rd[2] != null ? executionOutput.resolve(rd[2]) : executionOutput;
                List<String> includes = patterns(rd, 3);
                List<String> excludes = patterns(rd, 4);
                if ("true".equals(rd[1])) {
                    runtime.copyResourcesFiltered(dir, outputDir, filteringProperties(), includes, excludes);
                } else {
                    runtime.copyResources(dir, outputDir, includes, excludes);
                }
            }
        }
    }

    /** The POM to install: the flattened BOM when flatten-platform-bom applies, the project's pom.xml otherwise. */
    private Path pomToInstall() {
        String flattened = flattenedPomFile();
        if (flattened != null && !evaluateSkip("${skipPlatformBom}")) {
            return Path.of(flattened);
        }
        return pomFile();
    }

    private Path installedPlatformDescriptor() {
        return installedArtifactPath().resolveSibling(artifactId() + "-" + version() + "-" + version() + ".json");
    }

    /** quarkus-platform-bom-maven-plugin:generate-platform-descriptor */
    private void installPlatformDescriptor() {
        copyResources();
        Path generated = new PlatformDescriptorGenerator(platformDescriptor(), groupId(), artifactId(), version(),
                runtime.getProjectRoot().resolve(baseDir()), targetDir(),
                LocalRepository.path()).generate();
        if (generated == null) {
            return;
        }
        Path published = targetDir().resolve(generated.getFileName());
        try {
            if (!published.equals(generated)) {
                Files.copy(generated, published, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            Files.createDirectories(installedPlatformDescriptor().getParent());
            Files.copy(published, installedPlatformDescriptor(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new RuntimeException("[" + artifactId() + "] failed to install " + published, e);
        }
    }

    /** quarkus-platform-bom-maven-plugin:platform-properties */
    private void installPlatformProperties() {
        copyResources();
        Path propsFile = classesDir().resolve(platformPropertiesFileName());
        if (!Files.exists(propsFile)) {
            throw new RuntimeException("[" + artifactId() + "] failed to locate " + propsFile);
        }
        if (!evaluateSkip("${skipPlatformPrefixCheck}")) {
            java.util.Properties props = new java.util.Properties();
            try (var in = Files.newInputStream(propsFile)) {
                props.load(in);
            } catch (IOException e) {
                throw new RuntimeException("[" + artifactId() + "] failed to read " + propsFile, e);
            }
            List<String> invalid = props.stringPropertyNames().stream()
                    .filter(k -> !k.startsWith("platform."))
                    .sorted().toList();
            if (!invalid.isEmpty()) {
                throw new RuntimeException("[" + artifactId() + "] the following platform properties are missing the "
                        + "'platform.' prefix: " + String.join(", ", invalid));
            }
        }
        Path published = targetDir().resolve(artifactId() + "-" + version() + ".properties");
        try {
            Files.copy(propsFile, published, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new RuntimeException("[" + artifactId() + "] failed to copy " + propsFile + " to " + published, e);
        }
        runtime.installAttached(published, groupId(), artifactId(), version(), "properties");
    }

    /** Expands ${project.build.directory} and ${project.basedir} for this module. */
    private String expandProjectPaths(String value) {
        return value
                .replace("${project.build.directory}", targetDir().toString())
                .replace("${project.basedir}", runtime.getProjectRoot().resolve(baseDir()).toString())
                .replace("${basedir}", runtime.getProjectRoot().resolve(baseDir()).toString());
    }

    /** exec-maven-plugin:java in generate-sources: runs the main class in-process, in its own class loader. */
    private void runSourceGenerators(List<String> projectClasspath) {
        List<String> classpath = new ArrayList<>(projectClasspath);
        for (String entry : resolvePaths(generatorClasspath())) {
            if (!classpath.contains(entry)) classpath.add(entry);
        }
        for (SourceGenerator generator : sourceGenerators()) {
            if (evaluateSkip(generator.skipWhen())) continue;
            String[] args = generator.arguments().stream().map(this::expandProjectPaths).toArray(String[]::new);
            SourceGeneratorRunner.run(artifactId(), generator.mainClass(), args, classpath);
        }
    }

    /**
     * A fingerprint of everything the generated build data says about this module (classpaths, compiler arguments,
     * plugin configuration, ...), or null if it does not provide one. It is recorded when the module has been built
     * and compared by the next incremental build: a change to a pom, which the sources' timestamps can't show,
     * changes the fingerprint and so rebuilds the module.
     */
    public String buildDataFingerprint() {
        return null;
    }

    private Path buildDataFile() {
        return runtime.getProjectRoot().resolve(baseDir()).resolve("target").resolve("qraven-build-data");
    }

    /** Forget what the module was last built with, since a build is starting that may not finish. */
    private void clearBuildData() {
        if (buildDataFingerprint() == null) {
            return;
        }
        try {
            Files.deleteIfExists(buildDataFile());
        } catch (IOException e) {
            // best effort: without a recorded fingerprint the next incremental build rebuilds the module
        }
    }

    private void recordBuildData() {
        String fingerprint = buildDataFingerprint();
        if (fingerprint == null) {
            return;
        }
        try {
            Path file = buildDataFile();
            Files.createDirectories(file.getParent());
            Files.writeString(file, fingerprint);
        } catch (IOException e) {
            // best effort
        }
    }

    private boolean buildDataUnchanged(boolean explain) {
        String fingerprint = buildDataFingerprint();
        if (fingerprint == null) {
            return true;
        }
        try {
            Path file = buildDataFile();
            if (!Files.exists(file)) {
                if (explain) {
                    System.err.println("[incremental] [" + artifactId() + "] not up-to-date: no record of the build data it was built with");
                }
                return false;
            }
            if (!Files.readString(file).equals(fingerprint)) {
                if (explain) {
                    System.err.println("[incremental] [" + artifactId() + "] not up-to-date: build data changed");
                }
                return false;
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private boolean isUpToDate() {
        Path installedArtifact = installedArtifactPath();
        if (!Files.exists(installedArtifact)) {
            System.err.println("[incremental] [" + artifactId() + "] not up-to-date: installed artifact missing: " + installedArtifact);
            return false;
        }
        if (!buildDataUnchanged(true)) {
            return false;
        }

        long artifactMtime;
        try {
            artifactMtime = Files.getLastModifiedTime(installedArtifact).toMillis();
        } catch (IOException e) {
            return false;
        }

        for (ModuleBuild dep : dependencies) {
            if (dep.mainBuildSucceeded && !dep.wasSkippedIncremental()) {
                System.err.println("[incremental] [" + artifactId() + "] not up-to-date: dependency rebuilt: " + dep.artifactId());
                return false;
            }
        }

        if ("pom".equals(packaging())) {
            try {
                if (Files.getLastModifiedTime(pomFile()).toMillis() > artifactMtime) {
                    System.err.println("[incremental] [" + artifactId() + "] not up-to-date: pom.xml newer than artifact");
                    return false;
                }
                if (flattenedPomFile() != null
                        && Files.getLastModifiedTime(Path.of(flattenedPomFile())).toMillis() > artifactMtime) {
                    System.err.println("[incremental] [" + artifactId() + "] not up-to-date: flattened pom newer than artifact");
                    return false;
                }
                if (!platformDescriptor().isEmpty() && !Files.exists(installedPlatformDescriptor())) {
                    System.err.println("[incremental] [" + artifactId() + "] not up-to-date: platform descriptor not installed");
                    return false;
                }
                if (platformPropertiesFileName() != null) {
                    Path installedProps = installedArtifactPath().resolveSibling(
                            artifactId() + "-" + version() + ".properties");
                    if (!Files.exists(installedProps)
                            || Files.getLastModifiedTime(installedProps).toMillis() < newestResourceMtime()) {
                        System.err.println("[incremental] [" + artifactId() + "] not up-to-date: platform properties missing or older than resources");
                        return false;
                    }
                }
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        for (JarExecution jar : jarExecutions()) {
            Path input = classifierJarInput(jar);
            Path installed = installedArtifactPath().resolveSibling(
                    artifactId() + "-" + version() + "-" + jar.classifier() + ".jar");
            if (Files.exists(classifierJarFile(jar)) && !Files.exists(installed)) {
                System.err.println("[incremental] [" + artifactId() + "] not up-to-date: " + jar.classifier() + " jar not installed");
                return false;
            }
            if (newestMtime(input) > artifactMtime) {
                System.err.println("[incremental] [" + artifactId() + "] not up-to-date: " + jar.classifier() + " jar inputs newer");
                return false;
            }
        }

        long newestInput = newestMtime(sourceDir());
        if (newestInput > artifactMtime) {
            System.err.println("[incremental] [" + artifactId() + "] not up-to-date: sources newer than artifact");
            return false;
        }

        if (hasKotlinSources()) {
            newestInput = newestMtime(kotlinSourceDir());
            if (newestInput > artifactMtime) {
                System.err.println("[incremental] [" + artifactId() + "] not up-to-date: kotlin sources newer");
                return false;
            }
        }

        Path base = runtime.getProjectRoot().resolve(baseDir());
        for (String[] rd : resourceDirs()) {
            Path dir = base.resolve(rd[0]);
            if (Files.isDirectory(dir)) {
                newestInput = newestMtime(dir);
                if (newestInput > artifactMtime) {
                    System.err.println("[incremental] [" + artifactId() + "] not up-to-date: resources newer in " + rd[0]);
                    return false;
                }
            }
        }

        if (hasProtobufSources()) {
            newestInput = newestMtime(protoSourceDir());
            if (newestInput > artifactMtime) {
                System.err.println("[incremental] [" + artifactId() + "] not up-to-date: protobuf sources newer");
                return false;
            }
        }

        if (hasAntlrSources()) {
            newestInput = newestMtime(antlrSourceDir());
            if (newestInput > artifactMtime) {
                System.err.println("[incremental] [" + artifactId() + "] not up-to-date: antlr sources newer");
                return false;
            }
        }

        if (hasTestProtobufSources() && !evaluateSkip("${maven.test.skip}")) {
            newestInput = newestMtime(testProtoSourceDir());
            if (newestInput > artifactMtime) {
                System.err.println("[incremental] [" + artifactId() + "] not up-to-date: test protobuf sources newer");
                return false;
            }
        }

        if (hasTestJavaSources() && !evaluateSkip("${maven.test.skip}")) {
            newestInput = newestMtime(testSourceDir());
            if (newestInput > artifactMtime) {
                System.err.println("[incremental] [" + artifactId() + "] not up-to-date: test sources newer");
                return false;
            }
        }

        if (hasTestKotlinSources() && !evaluateSkip("${maven.test.skip}")) {
            newestInput = newestMtime(testKotlinSourceDir());
            if (newestInput > artifactMtime) {
                System.err.println("[incremental] [" + artifactId() + "] not up-to-date: test kotlin sources newer");
                return false;
            }
        }

        try {
            if (Files.getLastModifiedTime(pomFile()).toMillis() > artifactMtime) {
                System.err.println("[incremental] [" + artifactId() + "] not up-to-date: pom.xml newer than artifact");
                return false;
            }
        } catch (IOException e) {
            return false;
        }

        return true;
    }

    private long newestResourceMtime() {
        Path base = runtime.getProjectRoot().resolve(baseDir());
        long newest = 0;
        for (String[] rd : resourceDirs()) {
            newest = Math.max(newest, newestMtime(base.resolve(rd[0])));
        }
        return newest;
    }

    boolean hasChangedSources() {
        return changedSourcesReason() != null;
    }

    /** Why this module has to be rebuilt according to what is on disk, or null if nothing changed. */
    String changedSourcesReason() {
        Path installedArtifact = installedArtifactPath();
        if (!Files.exists(installedArtifact)) return "installed artifact missing";
        // a change to a pom (its own, a parent's, a BOM's) shows in the build data, not in any timestamp
        if (!buildDataUnchanged(false)) return "build data changed or not recorded";
        if (!platformDescriptor().isEmpty() && !Files.exists(installedPlatformDescriptor())) {
            return "platform descriptor not installed";
        }
        try {
            long artifactMtime = Files.getLastModifiedTime(installedArtifact).toMillis();
            String inputsReason = moduleInputs().changedSince(artifactMtime);
            if (inputsReason != null) return inputsReason;
            if (flattenedPomFile() != null
                    && Files.getLastModifiedTime(Path.of(flattenedPomFile())).toMillis() > artifactMtime) {
                return "flattened pom newer";
            }
            if (platformPropertiesFileName() != null && newestResourceMtime() > artifactMtime) {
                return "platform properties resources newer";
            }
        } catch (IOException e) {
            return "unreadable: " + e;
        }
        return null;
    }

    /** The files the installed artifact is built from; the check for stale bootstrap jars uses the same definition. */
    private ModuleInputs moduleInputs() {
        return new ModuleInputs(runtime.getProjectRoot().resolve(baseDir()), pomFile(), hasKotlinSources(),
                hasTestJavaSources(), hasTestKotlinSources(), hasProtobufSources(), hasTestProtobufSources(),
                hasAntlrSources(), Arrays.stream(resourceDirs()).map(rd -> rd[0]).toList(),
                jarExecutions().stream().map(this::classifierJarInput).toList());
    }

    public static long newestMtime(Path dir) {
        if (!Files.isDirectory(dir)) return 0;
        try (var stream = Files.walk(dir)) {
            return stream.map(p -> {
                try {
                    return Files.readAttributes(p, BasicFileAttributes.class).lastModifiedTime().toMillis();
                } catch (IOException e) {
                    return Long.MAX_VALUE; // unreadable: treat as changed (fail safe)
                }
            }).max(Long::compare).orElse(0L);
        } catch (IOException e) {
            return Long.MAX_VALUE;
        }
    }

    Path installedArtifactPath() {
        Path localRepo = LocalRepository.path();
        String ext = "pom".equals(packaging()) ? ".pom" : ".jar";
        return localRepo
                .resolve(groupId().replace('.', '/'))
                .resolve(artifactId())
                .resolve(version())
                .resolve(artifactId() + "-" + version() + ext);
    }

    private boolean hasCodeGenSourceFiles() {
        Path base = runtime.getProjectRoot().resolve(baseDir()).resolve("src/main");
        Path protoDir = base.resolve("proto");
        if (Files.isDirectory(protoDir)) {
            try (var stream = Files.walk(protoDir)) {
                if (stream.anyMatch(p -> p.getFileName().toString().endsWith(".proto"))) {
                    return true;
                }
            } catch (IOException e) {
                return true;
            }
        }
        Path avroDir = base.resolve("avro");
        if (Files.isDirectory(avroDir)) {
            try (var stream = Files.walk(avroDir)) {
                if (stream.anyMatch(p -> {
                    String name = p.getFileName().toString();
                    return name.endsWith(".avsc") || name.endsWith(".avpr") || name.endsWith(".avdl");
                })) {
                    return true;
                }
            } catch (IOException e) {
                return true;
            }
        }
        return false;
    }

    private boolean hasTestCodeGenSourceFiles() {
        Path base = runtime.getProjectRoot().resolve(baseDir()).resolve("src/test");
        Path protoDir = base.resolve("proto");
        if (Files.isDirectory(protoDir)) {
            try (var stream = Files.walk(protoDir)) {
                if (stream.anyMatch(p -> p.getFileName().toString().endsWith(".proto"))) {
                    return true;
                }
            } catch (IOException e) {
                return true;
            }
        }
        Path avroDir = base.resolve("avro");
        if (Files.isDirectory(avroDir)) {
            try (var stream = Files.walk(avroDir)) {
                if (stream.anyMatch(p -> {
                    String name = p.getFileName().toString();
                    return name.endsWith(".avsc") || name.endsWith(".avpr") || name.endsWith(".avdl");
                })) {
                    return true;
                }
            } catch (IOException e) {
                return true;
            }
        }
        return false;
    }

    public Path protoSourceDir() {
        return runtime.getProjectRoot().resolve(baseDir()).resolve("src/main/proto");
    }

    public Path testProtoSourceDir() {
        return runtime.getProjectRoot().resolve(baseDir()).resolve("src/test/proto");
    }

    public Path antlrSourceDir() {
        return runtime.getProjectRoot().resolve(baseDir()).resolve("src/main/antlr4");
    }

    public Path generatedProtobufDir() {
        return targetDir().resolve("generated-sources/protobuf");
    }

    public Path generatedTestProtobufDir() {
        return targetDir().resolve("generated-test-sources/protobuf");
    }

    public Path generatedAntlrDir() {
        return targetDir().resolve("generated-sources/antlr4");
    }

    protected static Map<String, String> parseProps(String packed) {
        if (packed == null || packed.isEmpty()) return Map.of();
        Map<String, String> map = new HashMap<>();
        for (String line : packed.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                map.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }
        return map;
    }

    static boolean evaluateSkip(String expression) {
        if (expression == null || expression.isEmpty()) return false;
        if (expression.startsWith("${") && expression.endsWith("}")) {
            String propName = expression.substring(2, expression.length() - 1);
            String value = System.getProperty(propName);
            return value != null && !"false".equalsIgnoreCase(value);
        }
        return "true".equalsIgnoreCase(expression);
    }

    private Path classifierJarFile(JarExecution jar) {
        return targetDir().resolve(artifactId() + "-" + version() + "-" + jar.classifier() + ".jar");
    }

    private Path classifierJarInput(JarExecution jar) {
        return Path.of(expandProjectPaths(jar.classesDirectory()));
    }

    /** maven-jar-plugin:jar with a classifier: packages the selected files of classesDirectory as an attached jar. */
    private void executeClassifierJar(JarExecution jar) throws IOException {
        Path outputJar = classifierJarFile(jar);
        Files.deleteIfExists(outputJar);
        Path input = classifierJarInput(jar);
        // select the files in a staging directory, which the regular jar creation then packages
        Path staging = targetDir().resolve("qraven-jar-" + jar.id());
        runtime.clean(staging);
        runtime.copyResources(input, staging, jar.includes(), jar.excludes());
        boolean empty = true;
        if (Files.isDirectory(staging)) {
            try (var files = Files.walk(staging)) {
                empty = files.noneMatch(Files::isRegularFile);
            }
        }
        if (empty && jar.skipIfEmpty()) {
            runtime.clean(staging);
            return;
        }
        Files.createDirectories(staging);
        runtime.createJar(staging, outputJar, manifestEntries(),
                new BuildRuntime.MavenDescriptor(groupId(), artifactId(), version(), pomFile()));
        runtime.clean(staging);
    }

    private void executeShade(ShadeExecution shade, List<String> fullClasspath) throws IOException {
        Path baseJar = jarFile();
        Path outputJar;
        if (shade.attached() && shade.classifier() != null) {
            outputJar = targetDir().resolve(
                    artifactId() + "-" + version() + "-" + shade.classifier() + ".jar");
        } else {
            outputJar = baseJar;
        }

        List<Path> jarsToMerge = new ArrayList<>();
        for (String cp : fullClasspath) {
            Path jar = Path.of(cp);
            if (!Files.exists(jar) || Files.isDirectory(jar)) continue;
            if (shade.includeArtifacts().isEmpty()) {
                jarsToMerge.add(jar);
            } else {
                String ga = extractGA(cp);
                if (ga != null && shade.includeArtifacts().contains(ga)) {
                    jarsToMerge.add(jar);
                }
            }
        }

        Map<String, List<String>> filterMap = new HashMap<>();
        for (ShadeFilter filter : shade.filters()) {
            filterMap.put(filter.artifact(), filter.excludes());
        }

        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        if (shade.mainClass() != null) {
            manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MAIN_CLASS, shade.mainClass());
        }

        Path tmpJar = outputJar.resolveSibling(outputJar.getFileName() + ".shade.tmp");
        Set<String> written = new HashSet<>();
        written.add("META-INF/MANIFEST.MF");

        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(tmpJar), manifest)) {
            copyShadeEntries(baseJar, out, written, null);
            for (Path jar : jarsToMerge) {
                String ga = extractGA(jar.toString());
                List<String> excludes = shadeExcludes(filterMap, ga);
                copyShadeEntries(jar, out, written, excludes);
            }
        }

        Files.move(tmpJar, outputJar, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static void copyShadeEntries(Path jarPath, java.util.jar.JarOutputStream out,
            Set<String> written, List<String> excludes) throws IOException {
        try (var in = new java.util.jar.JarInputStream(Files.newInputStream(jarPath))) {
            java.util.jar.JarEntry entry;
            while ((entry = in.getNextJarEntry()) != null) {
                String name = entry.getName();
                if (name.equals("META-INF/MANIFEST.MF")) continue;
                if (!written.add(name)) continue;
                if (excludes != null && matchesShadeExclude(name, excludes)) continue;
                out.putNextEntry(new java.util.jar.JarEntry(name));
                in.transferTo(out);
                out.closeEntry();
            }
        }
    }

    private static List<String> shadeExcludes(Map<String, List<String>> filterMap, String ga) {
        List<String> excludes = new ArrayList<>();
        if (ga != null) {
            List<String> specific = filterMap.get(ga);
            if (specific != null) excludes.addAll(specific);
        }
        List<String> wildcard = filterMap.get("*:*");
        if (wildcard != null) excludes.addAll(wildcard);
        return excludes.isEmpty() ? null : excludes;
    }

    private static boolean matchesShadeExclude(String name, List<String> excludes) {
        for (String pattern : excludes) {
            if (pattern.endsWith("/**")) {
                String prefix = pattern.substring(0, pattern.length() - 3);
                if (name.startsWith(prefix + "/") || name.equals(prefix)) return true;
            } else if (pattern.endsWith("/*")) {
                String prefix = pattern.substring(0, pattern.length() - 2);
                if (name.startsWith(prefix + "/") && !name.substring(prefix.length() + 1).contains("/")) return true;
            } else if (name.equals(pattern)) {
                return true;
            }
        }
        return false;
    }

    private static String extractGA(String jarPath) {
        String m2 = LocalRepository.prefix();
        if (!jarPath.startsWith(m2)) return null;
        String relative = jarPath.substring(m2.length());
        int lastSlash = relative.lastIndexOf('/');
        if (lastSlash < 0) return null;
        String beforeFile = relative.substring(0, lastSlash);
        int versionSlash = beforeFile.lastIndexOf('/');
        if (versionSlash < 0) return null;
        String beforeVersion = beforeFile.substring(0, versionSlash);
        int artifactSlash = beforeVersion.lastIndexOf('/');
        if (artifactSlash < 0) return null;
        String artifactId = beforeVersion.substring(artifactSlash + 1);
        String groupId = beforeVersion.substring(0, artifactSlash).replace('/', '.');
        return groupId + ":" + artifactId;
    }
}
