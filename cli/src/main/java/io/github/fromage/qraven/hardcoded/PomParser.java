package io.github.fromage.qraven.hardcoded;

import org.apache.maven.model.Dependency;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.model.Resource;
import org.apache.maven.model.building.DefaultModelBuilderFactory;
import org.apache.maven.model.building.DefaultModelBuildingRequest;
import org.apache.maven.model.building.ModelBuilder;
import org.apache.maven.model.building.ModelProblem;
import org.apache.maven.model.building.ModelBuildingException;
import org.apache.maven.model.building.ModelBuildingRequest;
import org.apache.maven.model.building.ModelBuildingResult;
import org.codehaus.plexus.util.xml.Xpp3Dom;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Collection;
import java.util.Collections;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Queue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;

public class PomParser {

    public interface ProgressListener {
        void update(String phase, String detail, int current, int total);
    }

    private record PomEntry(Path pomFile, Path baseDir) {}
    private record RawGAV(String groupId, String artifactId, String version) {}

    private final Path projectRoot;
    private final Path outputDir;
    private final DependencyResolver resolver;
    private final ThreadLocal<ModelBuilder> threadLocalModelBuilder =
            ThreadLocal.withInitial(() -> new DefaultModelBuilderFactory().newInstance());
    private final Path localRepoDir;
    private final ConcurrentLinkedQueue<String> warnings = new ConcurrentLinkedQueue<>();
    /** ERROR/FATAL model building problems (unresolvable parent or import, missing version...): the model is partial. */
    private final ConcurrentLinkedQueue<String> modelErrors = new ConcurrentLinkedQueue<>();
    private ProgressListener progressListener;
    private int threads = Runtime.getRuntime().availableProcessors();
    /** Test seam: called at the start of every model task of an incremental parse. */
    private volatile java.util.function.Consumer<Path> incrementalModelTaskHook;
    private long scanTimeMs;
    private long resolveTimeMs;
    private PhaseTimings timings = new PhaseTimings();

    public PomParser(Path projectRoot, DependencyResolver resolver) {
        this(projectRoot, projectRoot.resolve("target/qraven"), resolver);
    }

    public PomParser(Path projectRoot, Path outputDir, DependencyResolver resolver) {
        this.projectRoot = projectRoot;
        this.outputDir = outputDir;
        this.resolver = resolver;
        this.localRepoDir = resolver.getLocalRepoPath();
        resolver.setWarningConsumer(warnings::add);
    }

    public void setProgressListener(ProgressListener listener) {
        this.progressListener = listener;
    }

    /** Test seam: {@code hook} is called with the pom at the start of each model task of {@link #parseIncremental}. */
    public void setIncrementalModelTaskHook(java.util.function.Consumer<Path> hook) {
        this.incrementalModelTaskHook = hook;
    }

    public void setThreads(int threads) {
        this.threads = threads;
    }

    public List<String> getWarnings() {
        return new ArrayList<>(warnings);
    }

    public long getScanTimeMs() {
        return scanTimeMs;
    }

    public void setPhaseTimings(PhaseTimings timings) {
        this.timings = timings;
    }

    public long getResolveTimeMs() {
        return resolveTimeMs;
    }

    private void progress(String phase, String detail, int current, int total) {
        if (progressListener != null) {
            progressListener.update(phase, detail, current, total);
        }
    }

    public List<ModuleInfo> parseProject() {
        // Phase 1: Quick discover all pom paths and build reactor GAV map
        timings.reset();
        modelErrors.clear();
        long scanStart = System.currentTimeMillis();
        List<PomEntry> pomEntries = new ArrayList<>();
        Map<String, Path> reactorPoms = new LinkedHashMap<>();
        quickDiscoverPoms(projectRoot.resolve("pom.xml"), projectRoot, pomEntries, reactorPoms,
                new HashSet<>(), new HashSet<>());

        // Phase 2: Build effective models in parallel
        timings.lap("discover poms");
        int totalPoms = pomEntries.size();
        ModuleInfo[] moduleInfos = new ModuleInfo[totalPoms];
        Model[] modelArray = new Model[totalPoms];
        AtomicInteger scanCounter = new AtomicInteger();

        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>(totalPoms);
            for (int i = 0; i < totalPoms; i++) {
                final int idx = i;
                PomEntry entry = pomEntries.get(idx);
                futures.add(executor.submit(() -> {
                    Set<Path> inputs = Collections.synchronizedSet(new LinkedHashSet<>());
                    Map<Path, String> readHashes = new ConcurrentHashMap<>();
                    Model model = buildEffectiveModel(entry.pomFile, reactorPoms, inputs, readHashes);
                    if (model != null) {
                        ModuleInfo info = toModuleInfo(model, entry.baseDir);
                        info.setInputPomHashes(inputHashes(entry.pomFile, inputs, readHashes));
                        moduleInfos[idx] = info;
                        modelArray[idx] = model;
                    }
                    int done = scanCounter.incrementAndGet();
                    String name = moduleInfos[idx] != null
                            ? moduleInfos[idx].getArtifactId()
                            : entry.baseDir.getFileName().toString();
                    progress("scan", name, done, totalPoms);
                }));
            }
            for (Future<?> f : futures) {
                try { f.get(); } catch (Exception e) { /* errors logged in buildEffectiveModel */ }
            }
        } finally {
            executor.shutdown();
        }
        failOnModelErrors();

        // Assemble results preserving discovery order
        List<ModuleInfo> modules = new ArrayList<>();
        Map<String, Model> effectiveModels = new LinkedHashMap<>();
        for (int i = 0; i < totalPoms; i++) {
            if (moduleInfos[i] != null && modelArray[i] != null) {
                modules.add(moduleInfos[i]);
                effectiveModels.put(
                        moduleInfos[i].getGroupId() + ":" + moduleInfos[i].getArtifactId(),
                        modelArray[i]);
            }
        }

        scanTimeMs = System.currentTimeMillis() - scanStart;
        timings.lap("effective models");

        Set<String> reactorGAs = new LinkedHashSet<>();
        for (ModuleInfo m : modules) {
            reactorGAs.add(m.getGroupId() + ":" + m.getArtifactId());
        }

        resolver.setReactorGAs(reactorGAs);

        // Phase 3: Resolve dependencies in parallel
        long resolveStart = System.currentTimeMillis();
        AtomicInteger resolveCounter = new AtomicInteger();
        int totalModules = modules.size();
        List<String> resolveTimings = Collections.synchronizedList(new ArrayList<>());

        executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>(totalModules);
            for (ModuleInfo info : modules) {
                futures.add(executor.submit(() -> {
                    Model model = effectiveModels.get(
                            info.getGroupId() + ":" + info.getArtifactId());
                    if (model == null) return;

                    resolveOwn(model, info, reactorGAs, resolveTimings);

                    int done = resolveCounter.incrementAndGet();
                    progress("resolve", info.getArtifactId(), done, totalModules);
                }));
            }
            for (Future<?> f : futures) {
                try { f.get(); } catch (Exception e) { /* errors logged */ }
            }
        } finally {
            executor.shutdown();
        }

        resolveTimeMs = System.currentTimeMillis() - resolveStart;
        timings.lap("resolve dependencies");

        writeGenerateLog(resolveTimings, null);

        failOnUnresolvedDependencies();

        timings.lap("write generate.log");

        collectExtensionAndBuildMetadata(modules, modules, reactorGAs, effectiveModels);

        crossModulePhases(modules, reactorGAs);

        failOnUnresolvedDependencies();

        return modules;
    }

    /** The part of a module's data that only depends on its own model (and which coordinates are in the reactor). */
    private void resolveOwn(Model model, ModuleInfo info, Set<String> reactorGAs, List<String> resolveTimings) {
        resolver.setCurrentModule(info.getArtifactId());
        try {
            extractCompilerConfig(model, info, reactorGAs);
        } finally {
            resolver.setCurrentModule(null);
        }

        // Like Maven's reactor, build (and so also-make, and install) the parent before its children: a child
        // can't be resolved from the local repository without its parent POM.
        if (info.getParentArtifactId() != null
                && reactorGAs.contains(info.getParentGroupId() + ":" + info.getParentArtifactId())
                && !info.getParentArtifactId().equals(info.getArtifactId())
                && !info.getBuildOrderReactorDependencies().contains(info.getParentArtifactId())) {
            info.getBuildOrderReactorDependencies().add(info.getParentArtifactId());
        }

        // Same for the reactor modules that plugins depend on (e.g. enforcer rules): Maven resolves them from the
        // local repository when it runs the plugin.
        if (model.getBuild() != null) {
            List<Plugin> plugins = new ArrayList<>(model.getBuild().getPlugins());
            if (model.getBuild().getPluginManagement() != null) {
                plugins.addAll(model.getBuild().getPluginManagement().getPlugins());
            }
            for (Plugin plugin : plugins) {
                for (Dependency dep : plugin.getDependencies()) {
                    if (reactorGAs.contains(dep.getGroupId() + ":" + dep.getArtifactId())
                            && !dep.getArtifactId().equals(info.getArtifactId())
                            && !info.getBuildOrderReactorDependencies().contains(dep.getArtifactId())) {
                        info.getBuildOrderReactorDependencies().add(dep.getArtifactId());
                    }
                }
            }
        }

        addPlatformDescriptorBuildOrder(model, info, reactorGAs);

        if (!"pom".equals(info.getPackaging())) {
            resolver.setCurrentModule(info.getArtifactId());
            try {
                resolveDependencies(model, info, reactorGAs, resolveTimings);
            } finally {
                resolver.setCurrentModule(null);
            }
        }
    }

    /**
     * The platform descriptor describes the extensions of the BOM from their installed jars, so the module that
     * generates it is built after the BOM and after every reactor module it depends on, whatever their scope or type.
     */
    private void addPlatformDescriptorBuildOrder(Model model, ModuleInfo info, Set<String> reactorGAs) {
        if (model.getBuild() == null) return;
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"quarkus-platform-bom-maven-plugin".equals(plugin.getArtifactId())) continue;
            for (PluginExecution exec : plugin.getExecutions()) {
                if (!exec.getGoals().contains("generate-platform-descriptor") || "none".equals(exec.getPhase())) continue;
                List<String> ids = new ArrayList<>();
                for (Dependency dep : model.getDependencies()) {
                    if (reactorGAs.contains(dep.getGroupId() + ":" + dep.getArtifactId())) ids.add(dep.getArtifactId());
                }
                Xpp3Dom execConfig = (Xpp3Dom) exec.getConfiguration();
                Xpp3Dom pluginConfig = (Xpp3Dom) plugin.getConfiguration();
                String bomGroupId = extractConfigValue("bomGroupId", execConfig, pluginConfig);
                String bomArtifactId = extractConfigValue("bomArtifactId", execConfig, pluginConfig);
                if (bomArtifactId == null) bomArtifactId = info.getArtifactId().replaceFirst("-quarkus-platform-descriptor$", "");
                if (reactorGAs.contains((bomGroupId != null ? bomGroupId : info.getGroupId()) + ":" + bomArtifactId)) {
                    ids.add(bomArtifactId);
                }
                for (String id : ids) {
                    if (!id.equals(info.getArtifactId()) && !info.getBuildOrderReactorDependencies().contains(id)) {
                        info.getBuildOrderReactorDependencies().add(id);
                    }
                }
                return;
            }
        }
    }

    /** Extension descriptor and Quarkus build properties of {@code subset}, which need their effective models. */
    private void collectExtensionAndBuildMetadata(Collection<ModuleInfo> subset, List<ModuleInfo> modules,
                                                  Set<String> reactorGAs, Map<String, Model> effectiveModels) {
        List<String> allReactorGAsList = new ArrayList<>(reactorGAs);
        for (ModuleInfo info : subset) {
            if (info.isHasExtensionPlugin()) {
                Model model = effectiveModels.get(info.getGroupId() + ":" + info.getArtifactId());
                if (model != null) {
                    collectExtensionMetadata(model, info, allReactorGAsList);
                }
            }
        }
        timings.lap("extension metadata");

        for (ModuleInfo info : subset) {
            if (info.isHasQuarkusBuildPlugin() || info.isHasExtensionPlugin()) {
                Model model = effectiveModels.get(info.getGroupId() + ":" + info.getArtifactId());
                if (model != null) {
                    extractQuarkusBuildProperties(model, info, modules);
                }
            }
        }
        timings.lap("quarkus build properties");
    }

    /**
     * The phases that combine data of several modules: annotation processor and source generator classpaths, and the
     * Quarkus build metadata, which reads the reactor dependencies of a module. They are cheap, and recomputed from
     * scratch for all the modules they apply to, so incremental generation runs them in full.
     */
    private void crossModulePhases(List<ModuleInfo> modules, Set<String> reactorGAs) {
        resolveReactorAnnotationProcessorClasspaths(modules, reactorGAs);
        timings.lap("annotation processor classpaths");
        resolveSourceGeneratorClasspaths(modules, reactorGAs);
        timings.lap("source generator classpaths");

        collectQuarkusBuildMetadataInParallel(modules, reactorGAs);
        timings.lap("quarkus build metadata");

        Map<String, String> allReactorExtDeployments = new LinkedHashMap<>();
        for (ModuleInfo m : modules) {
            if (!m.isHasExtensionPlugin()) continue;
            String deployArtifact = m.getExtensionDescriptorProperties().get("deployment-artifact");
            if (deployArtifact != null) {
                allReactorExtDeployments.put(m.getGroupId() + ":" + m.getArtifactId(), deployArtifact);
            }
        }
        for (ModuleInfo m : modules) {
            if (m.isHasExtensionPlugin()) {
                m.setAllReactorExtensionDeployments(allReactorExtDeployments);
            }
        }
    }

    private void writeGenerateLog(List<String> resolveTimings, String header) {
        try {
            Path logDir = outputDir;
            Files.createDirectories(logDir);
            LogRotator.rotate(logDir, "generate");
            StringBuilder logContent = new StringBuilder();
            if (header != null) {
                logContent.append(header).append("\n\n");
            }
            logContent.append(resolver.resolutionCacheStats()).append("\n\n");
            for (String line : resolveTimings) {
                logContent.append(line).append("\n");
            }
            logContent.append("\n").append(resolver.transferStats());
            if (!warnings.isEmpty()) {
                logContent.append("\nWarnings:\n");
                for (String w : warnings) {
                    logContent.append("  ").append(w).append("\n");
                }
            }
            if (resolver.hasUnresolved()) {
                logContent.append("\nERROR: ").append(resolver.unresolvedReport());
            }
            Files.writeString(logDir.resolve("generate.log"),
                    logContent.toString(),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            // ignore
        }
    }

    /** What an incremental parse produced, or why it could not be used. */
    public record IncrementalResult(List<ModuleInfo> modules, List<String> recomputed, String fallbackReason) {
        public boolean usable() {
            return fallbackReason == null;
        }

        static IncrementalResult fallback(String reason) {
            return new IncrementalResult(null, List.of(), reason);
        }
    }

    /**
     * Brings a previous generation state up to date, redoing the expensive work (effective model and dependency
     * resolution) only for the modules whose input poms changed. Gives up, so the caller regenerates everything, when
     * the set of modules or their coordinates changed.
     * <p>
     * A module's own data only depends on its effective model and on which coordinates are in the reactor, so
     * unchanged modules keep what was stored. The cross-module phases are cheap and are always redone for every
     * module, which means nothing has to be reasoned about which modules read which.
     */
    public IncrementalResult parseIncremental(StateStore.State state) {
        timings.reset();
        long scanStart = System.currentTimeMillis();
        List<PomEntry> pomEntries = new ArrayList<>();
        Map<String, Path> reactorPoms = new LinkedHashMap<>();
        quickDiscoverPoms(projectRoot.resolve("pom.xml"), projectRoot, pomEntries, reactorPoms,
                new HashSet<>(), new HashSet<>());
        timings.lap("discover poms");

        List<ModuleInfo> stored;
        try {
            stored = state.modules();
        } catch (RuntimeException e) {
            // the state passed its checksum but a module does not decode: it cannot be trusted, regenerate
            return IncrementalResult.fallback("the previous generation state could not be read: " + e);
        }
        timings.lap("read state");

        Map<String, PomEntry> entriesByPom = new HashMap<>();
        for (PomEntry e : pomEntries) {
            entriesByPom.put(e.baseDir.resolve("pom.xml").toAbsolutePath().toString(), e);
        }
        Set<String> storedPoms = new HashSet<>();
        for (ModuleInfo m : stored) {
            storedPoms.add(m.getPomFile().toString());
        }
        if (!storedPoms.equals(entriesByPom.keySet())) {
            return IncrementalResult.fallback("modules were added or removed");
        }

        List<Integer> dirty = java.util.stream.IntStream.range(0, stored.size()).parallel()
                .filter(i -> !inputsUnchanged(stored.get(i))).boxed().sorted().toList();
        timings.lap("detect changed poms");
        if (dirty.isEmpty()) {
            return new IncrementalResult(stored, List.of(), null);
        }

        Set<String> reactorGAs = new LinkedHashSet<>();
        for (ModuleInfo m : stored) {
            reactorGAs.add(m.getGroupId() + ":" + m.getArtifactId());
        }
        resolver.setReactorGAs(reactorGAs);

        ModuleInfo[] fresh = new ModuleInfo[dirty.size()];
        Model[] models = new Model[dirty.size()];
        AtomicInteger modelCounter = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int k = 0; k < dirty.size(); k++) {
                final int slot = k;
                ModuleInfo old = stored.get(dirty.get(k));
                futures.add(executor.submit(() -> {
                    PomEntry entry = entriesByPom.get(old.getPomFile().toString());
                    var hook = incrementalModelTaskHook;
                    if (hook != null) {
                        hook.accept(entry.pomFile);
                    }
                    Set<Path> inputs = Collections.synchronizedSet(new LinkedHashSet<>());
                    Map<Path, String> readHashes = new ConcurrentHashMap<>();
                    Model model = buildEffectiveModel(entry.pomFile, reactorPoms, inputs, readHashes);
                    if (model != null) {
                        ModuleInfo info = toModuleInfo(model, entry.baseDir);
                        info.setInputPomHashes(inputHashes(entry.pomFile, inputs, readHashes));
                        fresh[slot] = info;
                        models[slot] = model;
                    }
                    progress("models", fresh[slot] != null ? fresh[slot].getArtifactId() : old.getArtifactId(),
                            modelCounter.incrementAndGet(), dirty.size());
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception e) {
                    // the caller starts a full parse with the same resolver: nothing queued may keep running
                    executor.shutdownNow();
                    return IncrementalResult.fallback("a module model failed to build: " + e);
                }
            }
        } finally {
            executor.shutdown();
        }
        if (!modelErrors.isEmpty()) {
            // the full generation reports them
            return IncrementalResult.fallback("a module model has errors");
        }
        scanTimeMs = System.currentTimeMillis() - scanStart;
        timings.lap("effective models (changed modules)");

        List<ModuleInfo> modules = new ArrayList<>(stored);
        Map<String, Model> effectiveModels = new LinkedHashMap<>();
        List<String> recomputed = new ArrayList<>();
        for (int k = 0; k < dirty.size(); k++) {
            ModuleInfo old = stored.get(dirty.get(k));
            ModuleInfo info = fresh[k];
            if (info == null) {
                return IncrementalResult.fallback("the model of " + old.getArtifactId() + " could not be built");
            }
            if (!java.util.Objects.equals(info.getGroupId(), old.getGroupId())
                    || !java.util.Objects.equals(info.getArtifactId(), old.getArtifactId())
                    || !java.util.Objects.equals(info.getVersion(), old.getVersion())
                    || !java.util.Objects.equals(info.getPackaging(), old.getPackaging())) {
                return IncrementalResult.fallback("the coordinates or packaging of " + old.getArtifactId()
                        + " changed");
            }
            modules.set(dirty.get(k), info);
            effectiveModels.put(info.getGroupId() + ":" + info.getArtifactId(), models[k]);
            recomputed.add(info.getGroupId() + ":" + info.getArtifactId());
        }

        List<ModuleInfo> changed = new ArrayList<>(dirty.size());
        for (int k = 0; k < dirty.size(); k++) {
            changed.add(fresh[k]);
        }
        List<String> resolveTimings = Collections.synchronizedList(new ArrayList<>());
        long resolveStart = System.currentTimeMillis();
        AtomicInteger resolveCounter = new AtomicInteger();
        executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (ModuleInfo info : changed) {
                futures.add(executor.submit(() -> {
                    resolveOwn(effectiveModels.get(info.getGroupId() + ":" + info.getArtifactId()), info,
                            reactorGAs, resolveTimings);
                    progress("resolve", info.getArtifactId(), resolveCounter.incrementAndGet(), changed.size());
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception e) {
                    /* errors are recorded by the resolver, as in a full generation */
                }
            }
        } finally {
            executor.shutdown();
        }
        resolveTimeMs = System.currentTimeMillis() - resolveStart;
        timings.lap("resolve dependencies (changed modules)");

        writeGenerateLog(resolveTimings, "Incremental generation: " + recomputed.size() + " of " + stored.size()
                + " modules recomputed: " + String.join(", ", recomputed));
        failOnUnresolvedDependencies();
        timings.lap("write generate.log");

        progress("metadata", "", 0, 0);
        collectExtensionAndBuildMetadata(changed, modules, reactorGAs, effectiveModels);
        crossModulePhases(modules, reactorGAs);
        failOnUnresolvedDependencies();
        return new IncrementalResult(modules, recomputed, null);
    }

    private boolean inputsUnchanged(ModuleInfo module) {
        if (module.getInputPomHashes().isEmpty()) {
            return false;
        }
        for (Map.Entry<String, String> input : module.getInputPomHashes().entrySet()) {
            Path pom = Path.of(input.getKey());
            if (!Files.exists(pom) || !pomHash(pom).equals(input.getValue())) {
                return false;
            }
        }
        return true;
    }

    /**
     * An ERROR or FATAL model building problem (an unresolvable parent or BOM import, a missing version...) leaves
     * the effective model partial, so the module would silently get a partial classpath. Stop here and name the
     * module, its pom and the problems.
     */
    private void failOnModelErrors() {
        if (modelErrors.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder("Cannot build the model of ")
                .append(modelErrors.size() == 1 ? "a module" : "some modules")
                .append(", it is not usable (model building problems):");
        for (String s : modelErrors) {
            sb.append("\n  ").append(s);
        }
        String report = sb.toString();
        try {
            Path logFile = projectRoot.resolve("target/qraven/generate.log");
            Files.createDirectories(logFile.getParent());
            String existing = Files.exists(logFile) ? Files.readString(logFile) : "";
            Files.writeString(logFile, existing + "\nERROR: " + report, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            // best effort, the report is also printed
        }
        throw new DependencyResolver.UnresolvedDependenciesException(report);
    }

    /**
     * A missing dependency means the generated build cannot work: modules would fail to compile with
     * misleading "package does not exist" errors. Stop here instead, and record why in generate.log.
     */
    private void failOnUnresolvedDependencies() {
        if (!resolver.hasUnresolved()) {
            return;
        }
        String report = resolver.unresolvedReport();
        try {
            Path logFile = outputDir.resolve("generate.log");
            Files.createDirectories(logFile.getParent());
            String existing = Files.exists(logFile) ? Files.readString(logFile) : "";
            if (!existing.contains("ERROR: ")) {
                Files.writeString(logFile, existing + "\nERROR: " + report, java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            // best effort, the report is also printed
        }
        throw new DependencyResolver.UnresolvedDependenciesException(report);
    }

    /** A module list that leads back to one of its own aggregators: Maven refuses it too. */
    public static final class ModuleCycleException extends RuntimeException {
        public ModuleCycleException(String message) {
            super(message);
        }
    }

    private void quickDiscoverPoms(Path pomFile, Path baseDir, List<PomEntry> result,
                                    Map<String, Path> reactorPoms, Set<Path> visited, Set<Path> active) {
        Path key = pomFile.toAbsolutePath().normalize();
        try {
            key = pomFile.toRealPath();
        } catch (IOException e) {
            // keep the normalized path
        }
        if (!visited.add(key)) {
            if (active.contains(key)) {
                throw new ModuleCycleException("Child module " + pomFile
                        + " forms an aggregation cycle: it is its own aggregator (like Maven, qraven refuses this)");
            }
            warnings.add("Module POM listed more than once, ignoring the repeat: " + pomFile);
            return;
        }
        active.add(key);
        result.add(new PomEntry(pomFile, baseDir));
        RawGAV gav = quickParseGAV(pomFile);
        if (gav != null && gav.groupId != null && gav.artifactId != null) {
            // Keyed by GAV so a request for another version does not resolve to the reactor source;
            // a missing or unresolved (property) version is keyed by GA, which matches any version.
            String ga = gav.groupId + ":" + gav.artifactId;
            boolean literal = gav.version != null && gav.version.indexOf('$') < 0;
            reactorPoms.put(literal ? ga + ":" + gav.version : ga, pomFile);
        }
        List<String> moduleNames = readModuleNames(pomFile);
        for (String moduleName : moduleNames) {
            Path moduleDir = baseDir.resolve(moduleName);
            Path modulePom = moduleDir.resolve("pom.xml");
            if (Files.exists(modulePom)) {
                quickDiscoverPoms(modulePom, moduleDir, result, reactorPoms, visited, active);
            } else {
                warnings.add("Module POM not found: " + modulePom);
            }
        }
        active.remove(key);
    }

    private XMLInputFactory discoveryXmlFactory;

    /** Created once: discovery is sequential, so the factory (not guaranteed thread-safe) is never shared across threads. */
    private XMLInputFactory discoveryXmlFactory() {
        if (discoveryXmlFactory == null) {
            XMLInputFactory factory = XMLInputFactory.newInstance();
            factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
            discoveryXmlFactory = factory;
        }
        return discoveryXmlFactory;
    }

    private RawGAV quickParseGAV(Path pomFile) {
        try (InputStream is = Files.newInputStream(pomFile)) {
            XMLStreamReader reader = discoveryXmlFactory().createXMLStreamReader(is);
            try {
                String groupId = null, artifactId = null, version = null;
                String parentGroupId = null, parentVersion = null;
                int depth = 0;
                boolean inParent = false;
                String currentElement = null;
                StringBuilder text = null;
                while (reader.hasNext()) {
                    int event = reader.next();
                    switch (event) {
                        case XMLStreamConstants.START_ELEMENT -> {
                            depth++;
                            String name = reader.getLocalName();
                            if (depth == 2 && "parent".equals(name)) {
                                inParent = true;
                            } else if (depth == 2 || (depth == 3 && inParent)) {
                                if ("groupId".equals(name) || "artifactId".equals(name) || "version".equals(name)) {
                                    currentElement = name;
                                    text = new StringBuilder();
                                }
                            }
                        }
                        case XMLStreamConstants.END_ELEMENT -> {
                            if (currentElement != null && text != null) {
                                String val = text.toString().trim();
                                if (inParent && depth == 3) {
                                    switch (currentElement) {
                                        case "groupId" -> parentGroupId = val;
                                        case "version" -> parentVersion = val;
                                    }
                                } else if (!inParent && depth == 2) {
                                    switch (currentElement) {
                                        case "groupId" -> groupId = val;
                                        case "artifactId" -> artifactId = val;
                                        case "version" -> version = val;
                                    }
                                }
                                currentElement = null;
                                text = null;
                            }
                            if (depth == 2 && "parent".equals(reader.getLocalName())) {
                                inParent = false;
                            }
                            depth--;
                            if (depth <= 0 && artifactId != null) break;
                        }
                        case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
                            if (text != null) text.append(reader.getText());
                        }
                    }
                }
                if (groupId == null) groupId = parentGroupId;
                if (version == null) version = parentVersion;
                return new RawGAV(groupId, artifactId, version);
            } finally {
                reader.close();
            }
        } catch (Exception e) {
            return null;
        }
    }

    private List<String> readModuleNames(Path pomFile) {
        List<String> modules = new ArrayList<>();
        try (InputStream is = Files.newInputStream(pomFile)) {
            XMLStreamReader reader = discoveryXmlFactory().createXMLStreamReader(is);
            try {
                boolean inModules = false;
                boolean inModule = false;
                StringBuilder moduleText = null;
                while (reader.hasNext()) {
                    int event = reader.next();
                    switch (event) {
                        case XMLStreamConstants.START_ELEMENT -> {
                            String name = reader.getLocalName();
                            if ("modules".equals(name)) {
                                inModules = true;
                            } else if (inModules && "module".equals(name)) {
                                inModule = true;
                                moduleText = new StringBuilder();
                            }
                        }
                        case XMLStreamConstants.END_ELEMENT -> {
                            String name = reader.getLocalName();
                            if ("module".equals(name) && inModule) {
                                String text = moduleText.toString().trim();
                                if (!text.isEmpty() && !modules.contains(text)) {
                                    modules.add(text);
                                }
                                inModule = false;
                                moduleText = null;
                            } else if ("modules".equals(name)) {
                                inModules = false;
                            }
                        }
                        case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
                            if (inModule && moduleText != null) {
                                moduleText.append(reader.getText());
                            }
                        }
                    }
                }
            } finally {
                reader.close();
            }
        } catch (Exception e) {
            warnings.add("Failed to read modules from " + pomFile + ": " + e.getMessage());
        }
        return modules;
    }

    private void collectExtensionMetadata(Model model, ModuleInfo info, List<String> reactorGAs) {
        info.getExtensionDescriptorProperties().put("groupId", info.getGroupId());
        info.getExtensionDescriptorProperties().put("artifactId", info.getArtifactId());
        info.getExtensionDescriptorProperties().put("version", info.getVersion());

        info.setExtensionProjectName(model.getName());
        info.setExtensionProjectDescription(model.getDescription());
        info.setExtensionReactorGAs(reactorGAs);

        String scmUrl = findScmUrl(model);
        info.setExtensionScmUrl(scmUrl);

        Properties props = model.getProperties();
        String release = props != null ? props.getProperty("maven.compiler.release") : null;
        info.setExtensionMinimumJavaVersion(release);

        List<String> modelDeps = new ArrayList<>();
        if (model.getDependencies() != null) {
            for (Dependency dep : model.getDependencies()) {
                String classifier = dep.getClassifier() != null ? dep.getClassifier() : "";
                String type = dep.getType() != null ? dep.getType() : "jar";
                String scope = dep.getScope() != null ? dep.getScope() : "compile";
                String version = dep.getVersion() != null ? dep.getVersion() : "";
                modelDeps.add(dep.getGroupId() + ":" + dep.getArtifactId() + ":"
                        + classifier + ":" + type + ":" + version + ":" + scope
                        + ":" + dep.isOptional());
            }
        }
        info.setExtensionModelDeps(modelDeps);

        if (model.getBuild() != null) {
            for (Plugin plugin : model.getBuild().getPlugins()) {
                if (!"quarkus-extension-maven-plugin".equals(plugin.getArtifactId())) continue;
                Xpp3Dom config = descriptorConfig(plugin);
                info.setExtensionParentFirstArtifacts(extractPluginListConfig(config, "parentFirstArtifacts", "parentFirstArtifact"));
                info.setExtensionRunnerParentFirstArtifacts(extractPluginListConfig(config, "runnerParentFirstArtifacts", "runnerParentFirstArtifact"));
                info.setExtensionExcludedArtifacts(extractPluginListConfig(config, "excludedArtifacts", "excludedArtifact"));
                info.setExtensionLesserPriorityArtifacts(extractPluginListConfig(config, "lesserPriorityArtifacts", "lesserPriorityArtifact"));
                info.setExtensionConditionalDependencies(extractPluginListConfig(config, "conditionalDependencies", "conditionalDependency"));
                info.setExtensionConditionalDevDependencies(extractPluginListConfig(config, "conditionalDevDependencies", "conditionalDevDependency"));
                info.setExtensionDependencyCondition(extractPluginListConfig(config, "dependencyCondition", "artifact"));
                extractCapabilities(config, info);
                break;
            }
        }
    }

    private void extractCapabilities(Xpp3Dom config, ModuleInfo info) {
        Xpp3Dom caps = config.getChild("capabilities");
        if (caps == null) return;
        List<String> provides = new ArrayList<>();
        List<String> requires = new ArrayList<>();
        for (Xpp3Dom child : caps.getChildren()) {
            String name = child.getName();
            String capStr = parseCapabilityElement(child);
            if (capStr == null) continue;
            if ("provides".equals(name)) {
                provides.add(capStr);
            } else if ("requires".equals(name)) {
                requires.add(capStr);
            }
        }
        info.setExtensionProvidesCapabilities(provides);
        info.setExtensionRequiresCapabilities(requires);
    }

    private String parseCapabilityElement(Xpp3Dom element) {
        if (element.getValue() != null && !element.getValue().isBlank()) {
            return element.getValue().trim();
        }
        Xpp3Dom nameNode = element.getChild("name");
        if (nameNode == null || nameNode.getValue() == null) return null;
        StringBuilder sb = new StringBuilder(nameNode.getValue().trim());
        Xpp3Dom onlyIf = element.getChild("onlyIf");
        if (onlyIf != null && onlyIf.getValue() != null) {
            sb.append("?").append(onlyIf.getValue().trim());
        }
        Xpp3Dom onlyIfNot = element.getChild("onlyIfNot");
        if (onlyIfNot != null && onlyIfNot.getValue() != null) {
            sb.append("?!").append(onlyIfNot.getValue().trim());
        }
        return sb.toString();
    }

    private List<String> extractPluginListConfig(Xpp3Dom config, String parentName, String childName) {
        Xpp3Dom parent = config.getChild(parentName);
        if (parent == null) return List.of();
        List<String> result = new ArrayList<>();
        for (Xpp3Dom child : parent.getChildren()) {
            if (child.getValue() != null && !child.getValue().isBlank()) {
                result.add(child.getValue());
            }
        }
        return result;
    }

    private String findScmUrl(Model model) {
        if (model.getScm() != null && model.getScm().getUrl() != null) {
            return model.getScm().getUrl();
        }
        return null;
    }


    /**
     * Builds the effective model. Every pom it was built from (this one, its parents, imported BOMs) is added to
     * {@code inputs}, since a change to any of them can change the model. The poms are read once, by the builder, and
     * the hash of the bytes it parsed is put in {@code readHashes}.
     */
    private Model buildEffectiveModel(Path pomFile, Map<String, Path> reactorPoms, Set<Path> inputs,
                                       Map<Path, String> readHashes) {
        inputs.add(pomFile.toAbsolutePath().normalize());
        try {
            DefaultModelBuildingRequest request = new DefaultModelBuildingRequest();
            BiConsumer<Path, byte[]> onRead = (pom, bytes) -> recordRead(readHashes, pom, bytes);
            request.setPomFile(pomFile.toFile());
            request.setModelSource(new HashingModelSource(pomFile.toFile(), onRead));
            request.setValidationLevel(ModelBuildingRequest.VALIDATION_LEVEL_MINIMAL);
            request.setProcessPlugins(true);
            request.setTwoPhaseBuilding(false);
            request.setSystemProperties(System.getProperties());
            request.setUserProperties(new Properties());
            request.setModelResolver(new LocalRepoModelResolver(localRepoDir, resolver, reactorPoms,
                    p -> inputs.add(p.toAbsolutePath().normalize()),
                    p -> new HashingModelSource(p.toFile(), onRead)));

            ModelBuilder builder = threadLocalModelBuilder.get();
            ModelBuildingResult result = builder.build(request);
            addLineage(result, inputs);
            return result.getEffectiveModel();
        } catch (ModelBuildingException e) {
            // any ERROR or FATAL problem leaves the effective model partial (missing managed versions, a missing
            // parent, ...), so the module is not usable; generation fails (the problems are only reported there, not
            // also as warnings)
            for (ModelProblem problem : e.getProblems()) {
                if (problem.getSeverity() != ModelProblem.Severity.WARNING) {
                    String modelId = problem.getModelId();
                    modelErrors.add(pomFile + (modelId == null || modelId.isEmpty() ? "" : " (" + modelId + ")")
                            + ": [" + problem.getSeverity() + "] " + problem.getMessage());
                } else {
                    warnings.add("Model building problem for " + pomFile + ": " + problem.getMessage());
                }
            }
            try {
                if (e.getResult() != null) {
                    addLineage(e.getResult(), inputs);
                }
                return e.getResult() != null ? e.getResult().getEffectiveModel() : null;
            } catch (Exception ex) {
                return null;
            }
        }
    }

    /** The parents the builder found through relativePath don't go through the model resolver. */
    private static void addLineage(ModelBuildingResult result, Set<Path> inputs) {
        for (String id : result.getModelIds()) {
            Model raw = result.getRawModel(id);
            if (raw != null && raw.getPomFile() != null) {
                inputs.add(raw.getPomFile().toPath().toAbsolutePath().normalize());
            }
        }
    }

    private final ConcurrentHashMap<Path, String> pomHashes = new ConcurrentHashMap<>();

    /** The bytes of a pom read by a model build, and their hash: the next read of the same pom is often identical. */
    private record HashedBytes(byte[] bytes, String hash) {
    }

    private final ConcurrentHashMap<Path, HashedBytes> readPoms = new ConcurrentHashMap<>();

    /** Marks a pom whose bytes differed between two reads of one model build: no real hash is equal to it. */
    private static final String CHANGED_DURING_BUILD = "changed-during-build";

    /** Test seam: called with a module's pom once its model is built, before the hashes of its input poms are taken. */
    private volatile java.util.function.Consumer<Path> modelBuiltHook;

    /** Test seam: {@code hook} is called with the module pom after its model was built, before its poms are hashed. */
    public void setModelBuiltHook(java.util.function.Consumer<Path> hook) {
        this.modelBuiltHook = hook;
    }

    private static String sha256(byte[] bytes) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(bytes), 0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A hash of a pom's content; poms are shared by many modules, so each is hashed once. */
    private String pomHash(Path pom) {
        return pomHashes.computeIfAbsent(pom, p -> {
            try {
                return sha256(Files.readAllBytes(p));
            } catch (IOException e) {
                return "unreadable";
            }
        });
    }

    /**
     * Records the hash of the bytes a model build parsed. A parent shared by many modules is read, unchanged, by
     * each of them: comparing the bytes is much cheaper than hashing them again.
     */
    private void recordRead(Map<Path, String> readHashes, Path pom, byte[] bytes) {
        HashedBytes known = readPoms.get(pom);
        String hash;
        if (known != null && java.util.Arrays.equals(known.bytes(), bytes)) {
            hash = known.hash();
        } else {
            hash = sha256(bytes);
            readPoms.put(pom, new HashedBytes(bytes, hash));
        }
        // read twice by one build with different content: the model is derived from either, remember neither
        readHashes.merge(pom, hash, (a, b) -> a.equals(b) ? a : CHANGED_DURING_BUILD);
    }

    /**
     * The hashes of the input poms of a model: of the bytes the builder parsed, and only for a pom it did not read
     * (it failed before, or it is not read through a model source) of the file as it is now.
     */
    private Map<String, String> inputHashes(Path modulePom, Set<Path> inputs, Map<Path, String> readHashes) {
        var hook = modelBuiltHook;
        if (hook != null) {
            hook.accept(modulePom);
        }
        Map<String, String> sorted = new java.util.TreeMap<>();
        for (Path p : inputs) {
            String hash = readHashes.get(p);
            sorted.put(p.toString(), hash != null ? hash : pomHash(p));
        }
        return new LinkedHashMap<>(sorted);
    }

    private ModuleInfo toModuleInfo(Model model, Path baseDir) {
        ModuleInfo info = new ModuleInfo();
        info.setGroupId(resolveGroupId(model));
        info.setArtifactId(model.getArtifactId());
        info.setVersion(resolveVersion(model));
        info.setPackaging(model.getPackaging() != null ? model.getPackaging() : "jar");
        info.setProjectName(model.getName());
        info.setProjectDescription(model.getDescription());
        if (model.getPrerequisites() != null) {
            info.setProjectMavenPrerequisite(model.getPrerequisites().getMaven());
        }
        if (model.getParent() != null) {
            info.setParentGroupId(model.getParent().getGroupId());
            info.setParentArtifactId(model.getParent().getArtifactId());
        }
        info.setBaseDir(projectRoot.relativize(baseDir));
        info.setPomFile(baseDir.resolve("pom.xml").toAbsolutePath());

        Path srcMain = baseDir.resolve("src/main/java");
        info.setHasJavaSources(Files.isDirectory(srcMain) && hasJavaFiles(srcMain));

        Path kotlinSrcMain = baseDir.resolve("src/main/kotlin");
        info.setHasKotlinSources(Files.isDirectory(kotlinSrcMain) && hasKotlinFiles(kotlinSrcMain));

        Path testSrcMain = baseDir.resolve("src/test/java");
        info.setHasTestJavaSources(Files.isDirectory(testSrcMain) && hasJavaFiles(testSrcMain));

        Path testKotlinSrcMain = baseDir.resolve("src/test/kotlin");
        info.setHasTestKotlinSources(Files.isDirectory(testKotlinSrcMain) && hasKotlinFiles(testKotlinSrcMain));

        extractResourceDirs(model, baseDir, info);
        detectCopyResources(model, baseDir, info);
        extractFilterProperties(model, info);
        detectJandexPlugin(model, info);
        detectSisuPlugin(model, info);
        detectModuleServicesPlugin(model, baseDir, info);
        detectTestJarGoal(model, info);
        detectProtobufPlugin(model, baseDir, info);
        detectAntlrPlugin(model, baseDir, info);
        detectKotlinPlugin(model, info);
        detectExtensionPlugin(model, info);
        detectQuarkusBuildPlugin(model, info);
        detectShadePlugin(model, info);
        detectClassifierJarExecutions(model, baseDir, info);
        detectPlatformBomPlugin(model, info);
        detectExecSourceGenerators(model, baseDir, info);
        detectBuildHelperSources(model, baseDir, info);
        detectFormatterPlugin(model, info);
        extractManifestEntries(model, info);

        return info;
    }

    private void extractResourceDirs(Model model, Path baseDir, ModuleInfo info) {
        List<ModuleInfo.ResourceDir> resourceDirs = new ArrayList<>();

        if (model.getBuild() != null && model.getBuild().getResources() != null
                && !model.getBuild().getResources().isEmpty()) {
            for (Resource resource : model.getBuild().getResources()) {
                String dir = resource.getDirectory();
                Path dirPath = Path.of(dir);
                if (dirPath.isAbsolute()) {
                    dirPath = baseDir.toAbsolutePath().relativize(dirPath);
                }
                if (Files.isDirectory(baseDir.resolve(dirPath))) {
                    resourceDirs.add(new ModuleInfo.ResourceDir(
                            dirPath.toString(), resource.isFiltering(),
                            resource.getTargetPath(),
                            List.copyOf(resource.getIncludes()), List.copyOf(resource.getExcludes())));
                }
            }
        } else {
            Path resMain = baseDir.resolve("src/main/resources");
            if (Files.isDirectory(resMain)) {
                resourceDirs.add(new ModuleInfo.ResourceDir("src/main/resources", false, null));
            }
        }

        info.setResourceDirs(resourceDirs);
    }

    /**
     * maven-resources-plugin:copy-resources executions copy resources anywhere, such as into target/classes
     * (the wrapper scripts that a codestart module packages). They are run right after the regular resources.
     */
    private void detectCopyResources(Model model, Path baseDir, ModuleInfo info) {
        if (model.getBuild() == null) return;
        List<ModuleInfo.CopyResources> executions = new ArrayList<>();
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"maven-resources-plugin".equals(plugin.getArtifactId())) continue;
            Xpp3Dom pluginConfig = (Xpp3Dom) plugin.getConfiguration();
            for (PluginExecution exec : plugin.getExecutions()) {
                if (!exec.getGoals().contains("copy-resources")) continue;
                Xpp3Dom execConfig = (Xpp3Dom) exec.getConfiguration();
                String outputDirectory = extractConfigValue("outputDirectory", execConfig, pluginConfig);
                Xpp3Dom resourcesNode = execConfig != null ? execConfig.getChild("resources") : null;
                if (resourcesNode == null && pluginConfig != null) resourcesNode = pluginConfig.getChild("resources");
                if (outputDirectory == null || resourcesNode == null) continue;
                List<ModuleInfo.ResourceDir> resources = new ArrayList<>();
                for (Xpp3Dom r : resourcesNode.getChildren("resource")) {
                    Xpp3Dom dir = r.getChild("directory");
                    if (dir == null || dir.getValue() == null || dir.getValue().isBlank()) continue;
                    Xpp3Dom filtering = r.getChild("filtering");
                    Xpp3Dom targetPath = r.getChild("targetPath");
                    resources.add(new ModuleInfo.ResourceDir(projectRelativePath(dir.getValue().trim(), baseDir),
                            filtering != null && "true".equals(filtering.getValue() == null ? null : filtering.getValue().trim()),
                            targetPath != null ? targetPath.getValue() : null,
                            childValues(r.getChild("includes")), childValues(r.getChild("excludes"))));
                }
                executions.add(new ModuleInfo.CopyResources(exec.getId(), projectRelativePath(outputDirectory.trim(), baseDir),
                        resources));
            }
        }
        info.setCopyResources(executions);
    }

    private static List<String> childValues(Xpp3Dom node) {
        List<String> values = new ArrayList<>();
        if (node != null) {
            for (Xpp3Dom child : node.getChildren()) {
                if (child.getValue() != null && !child.getValue().isBlank()) values.add(child.getValue().trim());
            }
        }
        return values;
    }

    /** An absolute path of the effective model, as a placeholder-based one relative to the module. */
    private static String projectRelativePath(String value, Path baseDir) {
        String portable = portablePath(value, baseDir);
        if (portable.startsWith("/")) {
            Path base = baseDir.toAbsolutePath().normalize();
            return "${project.basedir}/" + base.relativize(Path.of(portable).normalize());
        }
        return portable;
    }

    private void extractFilterProperties(Model model, ModuleInfo info) {
        boolean hasFiltering = info.getResourceDirs().stream().anyMatch(ModuleInfo.ResourceDir::filtering)
                || info.getCopyResources().stream().flatMap(c -> c.resources().stream())
                        .anyMatch(ModuleInfo.ResourceDir::filtering);
        if (!hasFiltering) return;

        Map<String, String> props = new LinkedHashMap<>();
        props.put("project.groupId", info.getGroupId());
        props.put("project.artifactId", info.getArtifactId());
        props.put("project.version", info.getVersion());
        if (model.getName() != null) props.put("project.name", model.getName());
        if (model.getDescription() != null) props.put("project.description", model.getDescription());

        Properties modelProps = model.getProperties();
        if (modelProps != null) {
            for (String key : modelProps.stringPropertyNames()) {
                props.put(key, modelProps.getProperty(key));
            }
        }

        info.setFilterProperties(props);
    }

    private void detectJandexPlugin(Model model, ModuleInfo info) {
        if (model.getBuild() == null) return;
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if ("jandex-maven-plugin".equals(plugin.getArtifactId())) {
                info.setNeedsJandexIndex(true);
                return;
            }
        }
    }

    /** io.github.dmlloyd.maven:module-services-plugin:generate writes META-INF/services from module-info.class. */
    private void detectModuleServicesPlugin(Model model, Path baseDir, ModuleInfo info) {
        if (model.getBuild() == null) return;
        List<ModuleInfo.ModuleServicesExecution> executions = new ArrayList<>();
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"module-services-plugin".equals(plugin.getArtifactId())) continue;
            Xpp3Dom pluginConfig = (Xpp3Dom) plugin.getConfiguration();
            for (PluginExecution exec : plugin.getExecutions()) {
                if (!exec.getGoals().contains("generate")) continue;
                Xpp3Dom execConfig = (Xpp3Dom) exec.getConfiguration();
                String classes = extractConfigValue("classesDirectory", execConfig, pluginConfig);
                String output = extractConfigValue("outputDirectory", execConfig, pluginConfig);
                List<String> excludes = extractConfigList("excludeServices", execConfig, pluginConfig);
                String skip = extractConfigValue("skip", execConfig, pluginConfig);
                executions.add(new ModuleInfo.ModuleServicesExecution(exec.getId(),
                        classes == null ? null : projectRelativePath(classes.trim(), baseDir),
                        output == null ? null : projectRelativePath(output.trim(), baseDir),
                        List.copyOf(excludes), skip == null ? null : skip.trim()));
            }
        }
        info.setModuleServices(executions);
    }

    /** maven-jar-plugin:test-jar attaches the test classes as the {@code tests} jar, which other builds depend on. */
    private void detectTestJarGoal(Model model, ModuleInfo info) {
        if (model.getBuild() == null) return;
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"maven-jar-plugin".equals(plugin.getArtifactId())) continue;
            for (PluginExecution exec : plugin.getExecutions()) {
                if (exec.getGoals().contains("test-jar")) {
                    info.setHasTestJarGoal(true);
                    return;
                }
            }
        }
    }

    private void detectSisuPlugin(Model model, ModuleInfo info) {
        if (model.getBuild() == null) return;
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if ("sisu-maven-plugin".equals(plugin.getArtifactId())) {
                info.setHasSisuPlugin(true);
                return;
            }
        }
    }

    /** The version of a {@code group:artifact:version[:type[:classifier]]} setting, or null if it isn't a resolved one. */
    private static String artifactVersion(String coordinates) {
        if (coordinates == null) return null;
        String[] parts = coordinates.trim().split(":");
        if (parts.length < 3) return null;
        String version = parts[2].trim();
        return version.isEmpty() || version.contains("${") ? null : version;
    }

    private void detectProtobufPlugin(Model model, Path baseDir, ModuleInfo info) {
        if (model.getBuild() == null) return;
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"protobuf-maven-plugin".equals(plugin.getArtifactId())) continue;

            boolean hasMainCompile = false;
            boolean hasTestCompile = false;
            boolean hasCustom = false;
            for (PluginExecution exec : plugin.getExecutions()) {
                for (String goal : exec.getGoals()) {
                    if ("compile".equals(goal)) hasMainCompile = true;
                    if ("test-compile".equals(goal)) hasTestCompile = true;
                    if ("compile-custom".equals(goal) || "test-compile-custom".equals(goal)) hasCustom = true;
                }
            }

            if (!hasMainCompile && !hasTestCompile) return;

            if (hasMainCompile) {
                Path protoDir = baseDir.resolve("src/main/proto");
                if (Files.isDirectory(protoDir)) {
                    try (var stream = Files.walk(protoDir)) {
                        if (stream.anyMatch(p -> p.toString().endsWith(".proto"))) {
                            info.setHasProtobufSources(true);
                        }
                    } catch (IOException e) {
                        // skip
                    }
                }
            }

            if (hasTestCompile) {
                Path testProtoDir = baseDir.resolve("src/test/proto");
                if (Files.isDirectory(testProtoDir)) {
                    try (var stream = Files.walk(testProtoDir)) {
                        if (stream.anyMatch(p -> p.toString().endsWith(".proto"))) {
                            info.setHasTestProtobufSources(true);
                        }
                    } catch (IOException e) {
                        // skip
                    }
                }
            }

            if (!info.isHasProtobufSources() && !info.isHasTestProtobufSources()) return;

            // the tools this module's own protobuf plugin is configured to run, which can differ from other modules'
            info.setProtobufProtocVersion(artifactVersion(pluginSetting(plugin, "protocArtifact")));
            info.setProtobufGrpcPluginVersion(artifactVersion(pluginSetting(plugin, "pluginArtifact")));

            Xpp3Dom config = (Xpp3Dom) plugin.getConfiguration();
            if (config != null) {
                Xpp3Dom pluginArtifact = config.getChild("pluginArtifact");
                if (pluginArtifact != null && pluginArtifact.getValue() != null
                        && pluginArtifact.getValue().contains("grpc-java")) {
                    info.setProtobufUsesGrpc(hasCustom);
                }
                Xpp3Dom protocPlugins = config.getChild("protocPlugins");
                if (protocPlugins != null && hasCustom) {
                    for (Xpp3Dom protocPlugin : protocPlugins.getChildren("protocPlugin")) {
                        Xpp3Dom mainClass = protocPlugin.getChild("mainClass");
                        if (mainClass != null && mainClass.getValue() != null
                                && mainClass.getValue().contains("MutinyGrpcGenerator")) {
                            info.setProtobufUsesMutiny(true);
                        }
                    }
                }
            }
            return;
        }
    }

    private void detectAntlrPlugin(Model model, Path baseDir, ModuleInfo info) {
        if (model.getBuild() == null) return;
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"antlr4-maven-plugin".equals(plugin.getArtifactId())) continue;

            Path antlrDir = baseDir.resolve("src/main/antlr4");
            if (!Files.isDirectory(antlrDir)) return;
            try (var stream = Files.walk(antlrDir)) {
                if (stream.noneMatch(p -> p.toString().endsWith(".g4"))) return;
            } catch (IOException e) {
                return;
            }

            info.setHasAntlrSources(true);

            boolean visitor = false;
            for (PluginExecution exec : plugin.getExecutions()) {
                Xpp3Dom execConfig = (Xpp3Dom) exec.getConfiguration();
                if (execConfig != null) {
                    Xpp3Dom visitorNode = execConfig.getChild("visitor");
                    if (visitorNode != null && "true".equals(visitorNode.getValue())) {
                        visitor = true;
                    }
                }
            }
            Xpp3Dom pluginConfig = (Xpp3Dom) plugin.getConfiguration();
            if (pluginConfig != null) {
                Xpp3Dom visitorNode = pluginConfig.getChild("visitor");
                if (visitorNode != null && "true".equals(visitorNode.getValue())) {
                    visitor = true;
                }
            }
            info.setAntlrVisitor(visitor);
            return;
        }
    }

    private void detectKotlinPlugin(Model model, ModuleInfo info) {
        if (model.getBuild() == null) return;
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"kotlin-maven-plugin".equals(plugin.getArtifactId())) continue;

            String kotlinVersion = plugin.getVersion();
            if (kotlinVersion != null && kotlinVersion.startsWith("${") && kotlinVersion.endsWith("}")) {
                String propName = kotlinVersion.substring(2, kotlinVersion.length() - 1);
                Properties props = model.getProperties();
                if (props != null) {
                    String resolved = props.getProperty(propName);
                    if (resolved != null) kotlinVersion = resolved;
                }
            }
            if (kotlinVersion == null || kotlinVersion.isBlank()) {
                Properties props = model.getProperties();
                if (props != null) {
                    kotlinVersion = props.getProperty("kotlin.version");
                }
            }

            info.setKotlinVersion(kotlinVersion);
            info.setKotlinLanguageVersion(pluginSetting(plugin, "languageVersion"));
            info.setKotlinApiVersion(pluginSetting(plugin, "apiVersion"));

            Xpp3Dom config = (Xpp3Dom) plugin.getConfiguration();
            if (config == null) return;

            Xpp3Dom compilerPlugins = config.getChild("compilerPlugins");
            if (compilerPlugins != null && kotlinVersion != null) {
                List<String> pluginJarPaths = new ArrayList<>();
                for (Xpp3Dom child : compilerPlugins.getChildren("plugin")) {
                    if (child.getValue() == null || child.getValue().isBlank()) continue;
                    String pluginName = child.getValue().trim();
                    String jarPath = resolveKotlinCompilerPluginJar(pluginName, kotlinVersion);
                    if (jarPath != null) {
                        pluginJarPaths.add(jarPath);
                    }
                }
                info.setKotlinCompilerPlugins(pluginJarPaths);
            }

            Xpp3Dom pluginOptions = config.getChild("pluginOptions");
            if (pluginOptions != null) {
                List<String> options = new ArrayList<>();
                for (Xpp3Dom child : pluginOptions.getChildren("option")) {
                    if (child.getValue() == null || child.getValue().isBlank()) continue;
                    String option = child.getValue().trim();
                    int colon = option.indexOf(':');
                    if (colon > 0) {
                        String prefix = option.substring(0, colon);
                        String rest = option.substring(colon + 1);
                        String pluginId = kotlinPluginId(prefix);
                        options.add(pluginId + ":" + rest);
                    } else {
                        options.add(option);
                    }
                }
                info.setKotlinPluginOptions(options);
            }
            return;
        }
    }

    /** A setting of a plugin: an execution's if one sets it, else the plugin's. */
    private String pluginSetting(Plugin plugin, String name) {
        String value = null;
        for (PluginExecution exec : plugin.getExecutions()) {
            String v = extractConfigValue(name, (Xpp3Dom) exec.getConfiguration(), null);
            if (v != null) value = v;
        }
        return value != null ? value : extractConfigValue(name, (Xpp3Dom) plugin.getConfiguration(), null);
    }

    private String resolveKotlinCompilerPluginJar(String pluginName, String kotlinVersion) {
        String artifactId = switch (pluginName) {
            case "all-open" -> "kotlin-allopen-compiler-plugin-embeddable";
            case "no-arg" -> "kotlin-noarg-compiler-plugin-embeddable";
            case "kotlinx-serialization" -> "kotlin-serialization-compiler-plugin-embeddable";
            case "sam-with-receiver" -> "kotlin-sam-with-receiver-compiler-plugin-embeddable";
            case "lombok" -> "kotlin-lombok-compiler-plugin-embeddable";
            default -> null;
        };
        if (artifactId == null) return null;

        Path jar = localRepoDir
                .resolve("org/jetbrains/kotlin")
                .resolve(artifactId)
                .resolve(kotlinVersion)
                .resolve(artifactId + "-" + kotlinVersion + ".jar");
        if (!Files.exists(jar)) {
            List<String> jars = resolver.resolveAnnotationProcessorPath(
                    "org.jetbrains.kotlin", artifactId, kotlinVersion, null);
            if (!jars.isEmpty()) {
                jar = Path.of(jars.get(0));
                Status.line("Resolved Kotlin compiler plugin " + pluginName + " (" + kotlinVersion + ")");
            } else {
                Status.warning("WARNING: could not resolve Kotlin compiler plugin " + pluginName
                        + " (org.jetbrains.kotlin:" + artifactId + ":" + kotlinVersion + ")");
                return null;
            }
        }
        String home = System.getProperty("user.home");
        String portable = LocalRepository.portable(jar.toString());
        if (portable.startsWith(LocalRepository.TOKEN)) {
            return portable;
        }
        if (jar.toString().startsWith(home)) {
            return "$HOME" + jar.toString().substring(home.length());
        }
        return jar.toString();
    }

    private static String kotlinPluginId(String shortName) {
        return switch (shortName) {
            case "all-open" -> "org.jetbrains.kotlin.allopen";
            case "no-arg" -> "org.jetbrains.kotlin.noarg";
            case "sam-with-receiver" -> "org.jetbrains.kotlin.samWithReceiver";
            case "kotlinx-serialization" -> "org.jetbrains.kotlinx.serialization";
            case "lombok" -> "org.jetbrains.kotlin.lombok";
            default -> shortName;
        };
    }

    private void detectExtensionPlugin(Model model, ModuleInfo info) {
        if (model.getBuild() == null) return;
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"quarkus-extension-maven-plugin".equals(plugin.getArtifactId())) continue;
            if (!hasDescriptorGoal(plugin)) continue;

            info.setHasExtensionPlugin(true);

            Xpp3Dom config = descriptorConfig(plugin);
            String skip = extractConfigValue("skipExtensionValidation", config, null);
            info.setExtensionValidationSkipWhen(skip != null ? skip : "${skipExtensionValidation}");

            Map<String, String> props = info.getExtensionDescriptorProperties();
            Xpp3Dom depNode = config.getChild("deployment");
            if (depNode != null && depNode.getValue() != null && !depNode.getValue().isBlank()) {
                props.put("deployment-artifact", depNode.getValue());
            }
            if (!props.containsKey("deployment-artifact")) {
                props.put("deployment-artifact",
                        info.getGroupId() + ":" + info.getArtifactId() + "-deployment:" + info.getVersion());
            }
            return;
        }
    }

    private static boolean hasDescriptorGoal(Plugin plugin) {
        for (PluginExecution exec : plugin.getExecutions()) {
            if (exec.getGoals().contains("extension-descriptor")) return true;
        }
        return false;
    }

    /**
     * The configuration the extension plugin's descriptor goal runs with: the plugin's, with each
     * {@code extension-descriptor} execution's settings on top, in order. A module can have several such
     * executions (a parent's that sets the deployment artifact, plus its own that sets a dependency
     * condition), and settings can be on the plugin or on an execution. A setting an execution gives
     * replaces the plugin's, and a later execution's replaces an earlier one's.
     */
    private static Xpp3Dom descriptorConfig(Plugin plugin) {
        Map<String, Xpp3Dom> settings = new LinkedHashMap<>();
        overlay(settings, (Xpp3Dom) plugin.getConfiguration());
        for (PluginExecution exec : plugin.getExecutions()) {
            if (exec.getGoals().contains("extension-descriptor")) {
                overlay(settings, (Xpp3Dom) exec.getConfiguration());
            }
        }
        Xpp3Dom merged = new Xpp3Dom("configuration");
        settings.values().forEach(merged::addChild);
        return merged;
    }

    private static void overlay(Map<String, Xpp3Dom> settings, Xpp3Dom config) {
        if (config == null) return;
        for (Xpp3Dom child : config.getChildren()) {
            settings.put(child.getName(), child);
        }
    }

    private void detectQuarkusBuildPlugin(Model model, ModuleInfo info) {
        if (model.getBuild() == null) return;
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"quarkus-maven-plugin".equals(plugin.getArtifactId())) continue;

            Xpp3Dom pluginConfig = (Xpp3Dom) plugin.getConfiguration();

            for (PluginExecution exec : plugin.getExecutions()) {
                Xpp3Dom execConfig = (Xpp3Dom) exec.getConfiguration();

                if (exec.getGoals().contains("build")) {
                    info.setHasQuarkusBuildPlugin(true);
                    // BuildMojo field is "skip", property "quarkus.build.skip"
                    String skip = extractConfigValue("skip", execConfig, pluginConfig);
                    info.setQuarkusBuildSkipWhen(skip != null ? skip : "${quarkus.build.skip}");
                }
                if (exec.getGoals().contains("generate-code")) {
                    info.setHasGenerateCodeGoal(true);
                    // GenerateCodeMojo field is "skipSourceGeneration", property "quarkus.generate-code.skip"
                    String skip = extractConfigValue("skipSourceGeneration", execConfig, pluginConfig);
                    info.setGenerateCodeSkipWhen(skip != null ? skip : "${quarkus.generate-code.skip}");
                }
                if (exec.getGoals().contains("generate-code-tests")) {
                    info.setHasGenerateCodeTestsGoal(true);
                }
            }
            return;
        }
    }

    private void detectPlatformBomPlugin(Model model, ModuleInfo info) {
        if (model.getBuild() == null) return;
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"quarkus-platform-bom-maven-plugin".equals(plugin.getArtifactId())) continue;

            Xpp3Dom pluginConfig = (Xpp3Dom) plugin.getConfiguration();
            for (PluginExecution exec : plugin.getExecutions()) {
                Xpp3Dom execConfig = (Xpp3Dom) exec.getConfiguration();
                if (exec.getGoals().contains("platform-properties")) {
                    String fileName = extractConfigValue("propertiesFileName", execConfig, pluginConfig);
                    info.setPlatformPropertiesFileName(fileName != null ? fileName : "platform-properties.properties");
                }
                if (exec.getGoals().contains("generate-platform-descriptor") && !"none".equals(exec.getPhase())) {
                    info.setPlatformDescriptor(platformDescriptorConfig(model, execConfig, pluginConfig));
                }
                if (exec.getGoals().contains("flatten-platform-bom")) {
                    List<String> excludeKeys = new ArrayList<>(
                            extractConfigList("excludeArtifactKeys", execConfig, pluginConfig));
                    List<String> excludeScopes = new ArrayList<>(
                            extractConfigList("excludeScopes", execConfig, pluginConfig));
                    String alphabetically = extractConfigValue("alphabetically", execConfig, pluginConfig);
                    info.setFlattenedBomModel(new PlatformBomFlattener(excludeKeys, excludeScopes,
                            alphabetically == null || Boolean.parseBoolean(alphabetically)).flatten(model));
                }
            }
            return;
        }
    }

    private static final List<String> DESCRIPTOR_VALUES = List.of("quarkusCoreGroupId", "quarkusCoreArtifactId",
            "bomGroupId", "bomArtifactId", "bomVersion", "overridesFile", "outputFile", "quarkusCoreVersion",
            "upstreamQuarkusCoreVersion", "skipArtifactIdCheck", "skipBomCheck", "skipCategoryCheck",
            "generateReleaseInfo");
    private static final List<String> DESCRIPTOR_LISTS = List.of("metadataOverrideArtifacts", "ignoredGroupIds",
            "ignoredArtifacts", "processGroupIds");

    /** The settings of quarkus-platform-bom-maven-plugin:generate-platform-descriptor that the build needs. */
    private Map<String, String> platformDescriptorConfig(Model model, Xpp3Dom execConfig, Xpp3Dom pluginConfig) {
        Map<String, String> config = new LinkedHashMap<>();
        config.put("generate", "true");
        for (String name : DESCRIPTOR_VALUES) {
            String value = extractConfigValue(name, execConfig, pluginConfig);
            if (value != null) config.put(name, value);
        }
        for (String name : DESCRIPTOR_LISTS) {
            List<String> values = extractConfigList(name, execConfig, pluginConfig);
            if (!values.isEmpty()) config.put(name, String.join(",", values));
        }
        for (String unsupported : List.of("platformRelease", "extensionDependencyCheck")) {
            for (Xpp3Dom c : new Xpp3Dom[] {execConfig, pluginConfig}) {
                if (c != null && c.getChild(unsupported) != null) {
                    warnings.add("[" + model.getArtifactId() + "] quarkus-platform-bom-maven-plugin:generate-platform-descriptor: <"
                            + unsupported + "> is not supported and is ignored");
                }
            }
        }
        return config;
    }

    private List<String> extractConfigList(String elementName, Xpp3Dom execConfig, Xpp3Dom pluginConfig) {
        for (Xpp3Dom config : new Xpp3Dom[] {execConfig, pluginConfig}) {
            if (config == null) continue;
            Xpp3Dom node = config.getChild(elementName);
            if (node == null) continue;
            List<String> values = new ArrayList<>();
            if (node.getChildCount() == 0 && node.getValue() != null) {
                // a plain value is a comma-separated list
                for (String v : node.getValue().split(",")) {
                    if (!v.isBlank()) values.add(v.trim());
                }
                return values;
            }
            for (Xpp3Dom child : node.getChildren()) {
                if (child.getValue() != null && !child.getValue().isBlank()) {
                    values.add(child.getValue().trim());
                }
            }
            return values;
        }
        return List.of();
    }

    /**
     * exec-maven-plugin:java executions bound to generate-sources, typically running a code generator
     * that lives in another module of the reactor (declared as a plugin dependency).
     */
    private void detectExecSourceGenerators(Model model, Path baseDir, ModuleInfo info) {
        if (model.getBuild() == null) return;
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"exec-maven-plugin".equals(plugin.getArtifactId())) continue;

            Xpp3Dom pluginConfig = (Xpp3Dom) plugin.getConfiguration();
            boolean includePluginDependencies = false;
            for (PluginExecution exec : plugin.getExecutions()) {
                if (!"generate-sources".equals(exec.getPhase()) || !exec.getGoals().contains("java")) continue;
                Xpp3Dom execConfig = (Xpp3Dom) exec.getConfiguration();
                String mainClass = extractConfigValue("mainClass", execConfig, pluginConfig);
                if (mainClass == null) continue;

                List<String> arguments = new ArrayList<>();
                for (String arg : extractConfigList("arguments", execConfig, pluginConfig)) {
                    arguments.add(portablePath(arg, baseDir));
                }
                String skip = extractConfigValue("skip", execConfig, pluginConfig);
                info.getSourceGenerators().add(new ModuleInfo.SourceGenerator(
                        mainClass, arguments, skip != null ? skip : "${exec.skip}"));
                includePluginDependencies |= Boolean.parseBoolean(
                        extractConfigValue("includePluginDependencies", execConfig, pluginConfig));
            }
            if (includePluginDependencies) {
                for (Dependency dep : plugin.getDependencies()) {
                    info.getGeneratorPluginDependencies().add(
                            dep.getGroupId() + ":" + dep.getArtifactId() + ":" + dep.getVersion());
                }
            }
            return;
        }
    }

    /** build-helper-maven-plugin:add-source roots. */
    private void detectBuildHelperSources(Model model, Path baseDir, ModuleInfo info) {
        if (model.getBuild() == null) return;
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"build-helper-maven-plugin".equals(plugin.getArtifactId())) continue;
            for (PluginExecution exec : plugin.getExecutions()) {
                if (!exec.getGoals().contains("add-source")) continue;
                for (String dir : extractConfigList("sources", (Xpp3Dom) exec.getConfiguration(),
                        (Xpp3Dom) plugin.getConfiguration())) {
                    String portable = portablePath(dir, baseDir);
                    if (!info.getAddedSourceDirs().contains(portable)) {
                        info.getAddedSourceDirs().add(portable);
                    }
                }
            }
            return;
        }
    }

    /**
     * The effective model has ${project.build.directory} and ${basedir} already interpolated to absolute
     * paths: turn them back into placeholders so that the generated build doesn't depend on the location.
     */
    private static String portablePath(String value, Path baseDir) {
        String base = baseDir.toAbsolutePath().normalize().toString();
        String target = baseDir.resolve("target").toAbsolutePath().normalize().toString();
        return value.replace(target, "${project.build.directory}").replace(base, "${project.basedir}");
    }

    /**
     * Resolves the classpath of the plugin dependencies of each module's source generators: reactor modules
     * (and their own classpath) are referenced by their installed jar, which also orders the build, and
     * other artifacts are resolved from the local repository.
     */
    private void resolveSourceGeneratorClasspaths(List<ModuleInfo> modules, Set<String> reactorGAs) {
        Map<String, ModuleInfo> byGA = new LinkedHashMap<>();
        Map<String, ModuleInfo> byArtifactId = new LinkedHashMap<>();
        for (ModuleInfo m : modules) {
            byGA.put(m.getGroupId() + ":" + m.getArtifactId(), m);
            byArtifactId.put(m.getArtifactId(), m);
        }
        for (ModuleInfo info : modules) {
            if (info.getGeneratorPluginDependencies().isEmpty()) continue;
            List<String> classpath = new ArrayList<>();
            for (String gav : info.getGeneratorPluginDependencies()) {
                String[] parts = gav.split(":");
                ModuleInfo reactorModule = byGA.get(parts[0] + ":" + parts[1]);
                if (reactorModule != null) {
                    addReactorModuleClasspath(reactorModule, byArtifactId, classpath, new HashSet<>());
                } else {
                    for (String path : resolver.resolveAnnotationProcessorPath(parts[0], parts[1], parts[2], null)) {
                        if (!classpath.contains(path)) classpath.add(path);
                    }
                }
            }
            info.setGeneratorClasspath(classpath);
        }
    }

    private void addReactorModuleClasspath(ModuleInfo module, Map<String, ModuleInfo> byArtifactId,
                                           List<String> classpath, Set<String> visited) {
        if (!visited.add(module.getArtifactId())) return;
        String jar = resolver.expectedArtifactPath(module.getGroupId(), module.getArtifactId(), module.getVersion());
        if (!classpath.contains(jar)) classpath.add(jar);
        for (String cp : module.getCompileClasspath()) {
            if (!classpath.contains(cp)) classpath.add(cp);
        }
        for (String depId : module.getReactorDependencies()) {
            ModuleInfo dep = byArtifactId.get(depId);
            if (dep != null) addReactorModuleClasspath(dep, byArtifactId, classpath, visited);
        }
    }

    private void detectFormatterPlugin(Model model, ModuleInfo info) {
        if (model.getBuild() == null) return;
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if ("formatter-maven-plugin".equals(plugin.getArtifactId())
                    && "net.revelc.code.formatter".equals(plugin.getGroupId())) {
                if (plugin.getVersion() != null && !plugin.getVersion().isBlank()) {
                    info.setFormatterPluginVersion(plugin.getVersion());
                }
            }
            if ("impsort-maven-plugin".equals(plugin.getArtifactId())
                    && "net.revelc.code".equals(plugin.getGroupId())) {
                info.setHasImpsortPlugin(true);
            }
            if ("maven-enforcer-plugin".equals(plugin.getArtifactId())
                    && "org.apache.maven.plugins".equals(plugin.getGroupId())) {
                info.setHasEnforcerPlugin(true);
            }
            if ("spotless-maven-plugin".equals(plugin.getArtifactId())
                    && "com.diffplug.spotless".equals(plugin.getGroupId())) {
                info.setHasSpotlessPlugin(true);
                if (plugin.getVersion() != null && !plugin.getVersion().isBlank()) {
                    info.setSpotlessPluginVersion(plugin.getVersion());
                }
            }
        }
    }

    /**
     * maven-jar-plugin:jar executions with a classifier (other than the default one) attach an extra jar to the
     * module, made of {@code classesDirectory} filtered by {@code includes}/{@code excludes}.
     */
    private void detectClassifierJarExecutions(Model model, Path baseDir, ModuleInfo info) {
        if (model.getBuild() == null) return;
        List<ModuleInfo.JarExecution> executions = new ArrayList<>();
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"maven-jar-plugin".equals(plugin.getArtifactId())) continue;
            Xpp3Dom pluginConfig = (Xpp3Dom) plugin.getConfiguration();
            for (PluginExecution exec : plugin.getExecutions()) {
                if (!exec.getGoals().contains("jar")) continue;
                Xpp3Dom execConfig = (Xpp3Dom) exec.getConfiguration();
                String classifier = extractConfigValue("classifier", execConfig, pluginConfig);
                if (classifier == null || classifier.isBlank()) continue;
                String classesDirectory = extractConfigValue("classesDirectory", execConfig, pluginConfig);
                classesDirectory = classesDirectory == null || classesDirectory.isBlank()
                        ? "${project.build.directory}/classes" : portablePath(classesDirectory.trim(), baseDir);
                String skipIfEmpty = extractConfigValue("skipIfEmpty", execConfig, pluginConfig);
                executions.add(new ModuleInfo.JarExecution(exec.getId(), classifier.trim(), classesDirectory,
                        extractConfigList("includes", execConfig, pluginConfig),
                        extractConfigList("excludes", execConfig, pluginConfig),
                        skipIfEmpty != null && Boolean.parseBoolean(skipIfEmpty.trim())));
            }
        }
        if (!executions.isEmpty()) {
            info.setJarExecutions(executions);
        }
    }

    private void detectShadePlugin(Model model, ModuleInfo info) {
        if (model.getBuild() == null) return;
        List<ModuleInfo.ShadeExecution> executions = new ArrayList<>();
        for (Plugin plugin : model.getBuild().getPlugins()) {
            if (!"maven-shade-plugin".equals(plugin.getArtifactId())) continue;

            Xpp3Dom pluginConfig = (Xpp3Dom) plugin.getConfiguration();

            for (PluginExecution exec : plugin.getExecutions()) {
                if (!exec.getGoals().contains("shade")) continue;

                Xpp3Dom execConfig = (Xpp3Dom) exec.getConfiguration();
                Xpp3Dom config = execConfig != null ? execConfig : pluginConfig;
                if (config == null) continue;

                boolean attached = false;
                String classifier = null;
                String mainClass = null;
                List<String> includeArtifacts = new ArrayList<>();
                List<ModuleInfo.ShadeFilter> filters = new ArrayList<>();

                Xpp3Dom attachedNode = config.getChild("shadedArtifactAttached");
                if (attachedNode != null) {
                    attached = "true".equals(attachedNode.getValue());
                }

                Xpp3Dom classifierNode = config.getChild("shadedClassifierName");
                if (classifierNode != null) {
                    classifier = classifierNode.getValue();
                }

                Xpp3Dom artifactSet = config.getChild("artifactSet");
                if (artifactSet != null) {
                    Xpp3Dom includes = artifactSet.getChild("includes");
                    if (includes != null) {
                        for (Xpp3Dom include : includes.getChildren("include")) {
                            if (include.getValue() != null) {
                                includeArtifacts.add(include.getValue().trim());
                            }
                        }
                    }
                }

                Xpp3Dom filtersNode = config.getChild("filters");
                if (filtersNode != null) {
                    for (Xpp3Dom filter : filtersNode.getChildren("filter")) {
                        Xpp3Dom artifactNode = filter.getChild("artifact");
                        if (artifactNode == null) continue;
                        String artifact = artifactNode.getValue();
                        List<String> excludes = new ArrayList<>();
                        Xpp3Dom excludesNode = filter.getChild("excludes");
                        if (excludesNode != null) {
                            for (Xpp3Dom exclude : excludesNode.getChildren("exclude")) {
                                if (exclude.getValue() != null) {
                                    excludes.add(exclude.getValue().trim());
                                }
                            }
                        }
                        if (!excludes.isEmpty()) {
                            filters.add(new ModuleInfo.ShadeFilter(artifact, excludes));
                        }
                    }
                }

                Xpp3Dom transformers = config.getChild("transformers");
                if (transformers != null) {
                    for (Xpp3Dom transformer : transformers.getChildren("transformer")) {
                        String impl = transformer.getAttribute("implementation");
                        if (impl != null && impl.contains("ManifestResourceTransformer")) {
                            Xpp3Dom mainClassNode = transformer.getChild("mainClass");
                            if (mainClassNode != null) {
                                mainClass = mainClassNode.getValue();
                            }
                        }
                    }
                }

                executions.add(new ModuleInfo.ShadeExecution(
                        exec.getId(), attached, classifier, includeArtifacts, filters, mainClass));
            }
        }
        if (!executions.isEmpty()) {
            info.setShadeExecutions(executions);
        }
    }

    private String extractConfigValue(String elementName, Xpp3Dom execConfig, Xpp3Dom pluginConfig) {
        if (execConfig != null) {
            Xpp3Dom node = execConfig.getChild(elementName);
            if (node != null && node.getValue() != null && !node.getValue().isBlank()) {
                return node.getValue();
            }
        }
        if (pluginConfig != null) {
            Xpp3Dom node = pluginConfig.getChild(elementName);
            if (node != null && node.getValue() != null && !node.getValue().isBlank()) {
                return node.getValue();
            }
        }
        return null;
    }

    private void extractQuarkusBuildProperties(Model model, ModuleInfo info, List<ModuleInfo> modules) {
        Map<String, String> buildProps = new LinkedHashMap<>();
        Properties modelProps = model.getProperties();
        if (modelProps != null) {
            for (String key : modelProps.stringPropertyNames()) {
                if (key.startsWith("quarkus.") || key.startsWith("platform.") || key.startsWith("avro.codegen.")) {
                    buildProps.put(key, modelProps.getProperty(key));
                }
            }
        }
        buildProps.putIfAbsent("quarkus.application.name", info.getArtifactId());
        buildProps.putIfAbsent("quarkus.application.version", info.getVersion());
        collectPlatformProperties(model, buildProps, modules);
        info.setQuarkusBuildProperties(buildProps);
    }

    /**
     * Each module's metadata only depends on the other modules' classpaths and extension properties, which are
     * final by now, and is written to that module alone, so modules can be processed independently.
     */
    private void collectQuarkusBuildMetadataInParallel(List<ModuleInfo> modules, Set<String> reactorGAs) {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (ModuleInfo info : modules) {
                if (info.isHasQuarkusBuildPlugin() || info.isHasExtensionPlugin()) {
                    futures.add(pool.submit(() -> {
                        resolver.setCurrentModule(info.getArtifactId());
                        try {
                            collectQuarkusBuildMetadata(info, reactorGAs, modules);
                        } finally {
                            resolver.setCurrentModule(null);
                        }
                    }));
                }
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof RuntimeException re) throw re;
                    throw new RuntimeException(e.getCause());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }
        } finally {
            pool.shutdown();
        }
    }

    private void collectQuarkusBuildMetadata(ModuleInfo info, Set<String> reactorGAs,
                                              List<ModuleInfo> allModules) {
        List<String> extensionArtifacts = new ArrayList<>();
        Map<String, String> extensionDevProps = new LinkedHashMap<>();
        Set<String> deploymentGAVs = new LinkedHashSet<>();

        for (String jarPath : info.getCompileClasspath()) {
            scanExtensionJar(jarPath, extensionArtifacts, extensionDevProps, deploymentGAVs);
        }

        // also scan reactor dependencies for extension properties
        // include optional transitive deps to match what addReactorJars adds at build time
        Set<String> reactorDepIds = new LinkedHashSet<>(info.getReactorDependencies());
        Set<String> excludedReactorDeps = new LinkedHashSet<>();
        collectTransitiveReactorDeps(reactorDepIds, allModules, excludedReactorDeps, true);
        for (String depId : reactorDepIds) {
            for (ModuleInfo m : moduleIndex(allModules).withArtifactId(depId)) {
                if ("pom".equals(m.getPackaging())) continue;
                if (m.isHasExtensionPlugin()) {
                    // Build extension properties from POM data (avoids stale JAR data)
                    buildReactorExtensionProps(m, extensionArtifacts, extensionDevProps, deploymentGAVs);
                } else {
                    String jarPath = resolver.resolveArtifactPath(m.getGroupId(), m.getArtifactId(), m.getVersion());
                    if (jarPath != null) {
                        scanExtensionJar(jarPath, extensionArtifacts, extensionDevProps, deploymentGAVs);
                    }
                }
                break;
            }
        }

        // Also scan reactor deps' external classpath jars for extensions
        // At build time, addReactorJars() adds these to the full classpath
        for (String depId : reactorDepIds) {
            for (ModuleInfo m : moduleIndex(allModules).withArtifactId(depId)) {
                if ("pom".equals(m.getPackaging())) continue;
                for (String jarPath : m.getCompileClasspath()) {
                    scanExtensionJar(jarPath, extensionArtifacts, extensionDevProps, deploymentGAVs);
                }
                break;
            }
        }

        // Build excluded deployment artifact set from excluded reactor deps
        Set<String> excludedDeploymentGAs = new LinkedHashSet<>();
        for (String excludedId : excludedReactorDeps) {
            for (ModuleInfo m : moduleIndex(allModules).withArtifactId(excludedId)) {
                if (m.isHasExtensionPlugin()) {
                    String deployGA = m.getExtensionDescriptorProperties().get("deployment-artifact");
                    if (deployGA != null) {
                        String[] parts = deployGA.split(":");
                        if (parts.length >= 2) {
                            excludedDeploymentGAs.add(parts[0] + ":" + parts[1]);
                        }
                    }
                }
                break;
            }
        }

        info.setRuntimeExtensionArtifacts(extensionArtifacts);
        info.setExtensionDevProperties(extensionDevProps);

        List<String> deploymentClasspath = resolveDeploymentClasspath(deploymentGAVs, info,
                reactorGAs, allModules, excludedDeploymentGAs);
        info.setDeploymentClasspath(deploymentClasspath);
        info.setHasCodeGenProviders(
                checkHasCodeGenProviders(deploymentClasspath, deploymentGAVs, reactorGAs, allModules, info));

        scanCodegenToolVersions(info, deploymentClasspath, reactorDepIds, allModules);
    }

    private void scanCodegenToolVersions(ModuleInfo info, List<String> deploymentClasspath,
                                          Set<String> reactorDepIds, List<ModuleInfo> allModules) {
        String protocVersion = null;
        String grpcVersion = null;
        String quarkusGrpcVersion = null;

        for (String jarPath : deploymentClasspath) {
            String[] gav = parseGAVFromM2Path3(jarPath);
            if (gav == null) continue;
            if ("com.google.protobuf".equals(gav[0]) && "protobuf-java".equals(gav[1])) {
                protocVersion = gav[2];
            } else if ("io.grpc".equals(gav[0]) && "grpc-core".equals(gav[1])) {
                grpcVersion = gav[2];
            } else if ("io.quarkus".equals(gav[0]) && "quarkus-grpc-protoc-plugin".equals(gav[1])) {
                quarkusGrpcVersion = gav[2];
            }
        }

        for (String jarPath : info.getCompileClasspath()) {
            String[] gav = parseGAVFromM2Path3(jarPath);
            if (gav == null) continue;
            if (protocVersion == null && "com.google.protobuf".equals(gav[0]) && "protobuf-java".equals(gav[1])) {
                protocVersion = gav[2];
            }
            if (grpcVersion == null && "io.grpc".equals(gav[0]) && "grpc-core".equals(gav[1])) {
                grpcVersion = gav[2];
            }
            if (quarkusGrpcVersion == null && "io.quarkus".equals(gav[0]) && "quarkus-grpc-protoc-plugin".equals(gav[1])) {
                quarkusGrpcVersion = gav[2];
            }
        }

        for (String depId : reactorDepIds) {
            if (protocVersion != null && grpcVersion != null && quarkusGrpcVersion != null) break;
            for (ModuleInfo m : moduleIndex(allModules).withArtifactId(depId)) {
                if ("pom".equals(m.getPackaging())) continue;
                if (quarkusGrpcVersion == null && "quarkus-grpc-protoc-plugin".equals(m.getArtifactId())) {
                    quarkusGrpcVersion = m.getVersion();
                }
                for (String jarPath : m.getCompileClasspath()) {
                    String[] gav = parseGAVFromM2Path3(jarPath);
                    if (gav == null) continue;
                    if (protocVersion == null && "com.google.protobuf".equals(gav[0]) && "protobuf-java".equals(gav[1])) {
                        protocVersion = gav[2];
                    }
                    if (grpcVersion == null && "io.grpc".equals(gav[0]) && "grpc-core".equals(gav[1])) {
                        grpcVersion = gav[2];
                    }
                    if (quarkusGrpcVersion == null && "io.quarkus".equals(gav[0]) && "quarkus-grpc-protoc-plugin".equals(gav[1])) {
                        quarkusGrpcVersion = gav[2];
                    }
                }
                break;
            }
        }

        info.setProtocVersion(protocVersion);
        info.setGrpcVersion(grpcVersion);
        info.setQuarkusGrpcVersion(quarkusGrpcVersion);
    }

    private static String[] parseGAVFromM2Path3(String jarPath) {
        String m2 = LocalRepository.prefix();
        if (!jarPath.startsWith(m2)) return null;
        String relative = jarPath.substring(m2.length());
        int lastSlash = relative.lastIndexOf('/');
        if (lastSlash < 0) return null;
        String beforeFile = relative.substring(0, lastSlash);
        int versionSlash = beforeFile.lastIndexOf('/');
        if (versionSlash < 0) return null;
        String version = beforeFile.substring(versionSlash + 1);
        String beforeVersion = beforeFile.substring(0, versionSlash);
        int artifactSlash = beforeVersion.lastIndexOf('/');
        if (artifactSlash < 0) return null;
        String artifactId = beforeVersion.substring(artifactSlash + 1);
        String groupId = beforeVersion.substring(0, artifactSlash).replace('/', '.');
        return new String[] { groupId, artifactId, version };
    }

    private static final String CODEGEN_SERVICE = "META-INF/services/io.quarkus.deployment.CodeGenProvider";

    private boolean checkHasCodeGenProviders(List<String> deploymentClasspath,
            Set<String> deploymentGAVs, Set<String> reactorGAs, List<ModuleInfo> allModules,
            ModuleInfo module) {
        // Check reactor deployment modules and their transitive deps
        for (String gav : deploymentGAVs) {
            String[] parts = gav.split(":");
            if (parts.length < 2) continue;
            String ga = parts[0] + ":" + parts[1];
            if (!reactorGAs.contains(ga)) continue;
            Set<String> deployModuleAndDeps = new LinkedHashSet<>();
            deployModuleAndDeps.add(parts[1]);
            for (ModuleInfo m : moduleIndex(allModules).withArtifactId(parts[1])) {
                if (m.getGroupId().equals(parts[0])) {
                    deployModuleAndDeps.addAll(m.getReactorDependencies());
                    collectTransitiveReactorDeps(deployModuleAndDeps, allModules, new LinkedHashSet<>());
                    break;
                }
            }
            for (String depId : deployModuleAndDeps) {
                for (ModuleInfo m : moduleIndex(allModules).withArtifactId(depId)) {
                    if (hasCodegenServiceInSources(m)) return true;
                    break;
                }
            }
        }
        // Check module's reactor dependencies (e.g. quarkus-grpc-codegen)
        Set<String> reactorDepIds = new LinkedHashSet<>(module.getReactorDependencies());
        collectTransitiveReactorDeps(reactorDepIds, allModules, new LinkedHashSet<>());
        for (String depId : reactorDepIds) {
            for (ModuleInfo m : moduleIndex(allModules).withArtifactId(depId)) {
                if (hasCodegenServiceInSources(m)) return true;
                break;
            }
        }
        // Check external jars
        for (String jarPath : deploymentClasspath) {
            if (hasCodegenServiceInJar(jarPath)) return true;
        }
        return false;
    }

    private final ConcurrentHashMap<String, Boolean> codegenServiceInSources = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> codegenServiceInJars = new ConcurrentHashMap<>();

    private boolean hasCodegenServiceInSources(ModuleInfo m) {
        java.nio.file.Path resourcesService = projectRoot.resolve(m.getBaseDir())
                .resolve("src/main/resources/" + CODEGEN_SERVICE);
        return codegenServiceInSources.computeIfAbsent(resourcesService.toString(),
                k -> java.nio.file.Files.exists(resourcesService));
    }

    private boolean hasCodegenServiceInJar(String jarPath) {
        return codegenServiceInJars.computeIfAbsent(jarPath, k -> {
            java.nio.file.Path p = java.nio.file.Path.of(k);
            if (!java.nio.file.Files.exists(p) || java.nio.file.Files.isDirectory(p)) return false;
            try (java.util.jar.JarFile jar = new java.util.jar.JarFile(p.toFile())) {
                return jar.getEntry(CODEGEN_SERVICE) != null;
            } catch (Exception e) {
                return false;
            }
        });
    }

    private void buildReactorExtensionProps(ModuleInfo m, List<String> extensionArtifacts,
                                               Map<String, String> extensionDevProps, Set<String> deploymentGAVs) {
        String ga = m.getGroupId() + ":" + m.getArtifactId();
        if (extensionArtifacts.contains(ga)) return;

        String deploymentArtifact = m.getExtensionDescriptorProperties().get("deployment-artifact");
        if (deploymentArtifact == null) return;

        extensionArtifacts.add(ga);
        deploymentGAVs.add(deploymentArtifact);

        StringBuilder packed = new StringBuilder();
        packed.append("deployment-artifact=").append(deploymentArtifact).append("\n");

        if (!m.getExtensionParentFirstArtifacts().isEmpty()) {
            packed.append("parent-first-artifacts=")
                    .append(String.join(",", m.getExtensionParentFirstArtifacts())).append("\n");
        }
        if (!m.getExtensionRunnerParentFirstArtifacts().isEmpty()) {
            packed.append("runner-parent-first-artifacts=")
                    .append(String.join(",", m.getExtensionRunnerParentFirstArtifacts())).append("\n");
        }
        if (!m.getExtensionExcludedArtifacts().isEmpty()) {
            packed.append("excluded-artifacts=")
                    .append(String.join(",", m.getExtensionExcludedArtifacts())).append("\n");
        }
        if (!m.getExtensionLesserPriorityArtifacts().isEmpty()) {
            packed.append("lesser-priority-artifacts=")
                    .append(String.join(",", m.getExtensionLesserPriorityArtifacts())).append("\n");
        }
        if (!m.getExtensionProvidesCapabilities().isEmpty()) {
            packed.append("provides-capabilities=")
                    .append(String.join(",", m.getExtensionProvidesCapabilities())).append("\n");
        }
        if (!m.getExtensionRequiresCapabilities().isEmpty()) {
            packed.append("requires-capabilities=")
                    .append(String.join(",", m.getExtensionRequiresCapabilities())).append("\n");
        }

        extensionDevProps.put(ga, packed.toString());
    }

    /**
     * Modules by artifactId, in the order of the list they were built from. The metadata phase looks modules
     * up thousands of times per module, which was a linear scan over every module each time.
     */
    private static final class ModuleIndex {
        final List<ModuleInfo> source;
        final int size;
        private final Map<String, List<ModuleInfo>> byArtifactId = new HashMap<>();

        ModuleIndex(List<ModuleInfo> modules) {
            this.source = modules;
            this.size = modules.size();
            for (ModuleInfo m : modules) {
                byArtifactId.computeIfAbsent(m.getArtifactId(), k -> new ArrayList<>(1)).add(m);
            }
        }

        /** All modules with this artifactId, in list order (usually exactly one). */
        List<ModuleInfo> withArtifactId(String artifactId) {
            return byArtifactId.getOrDefault(artifactId, List.of());
        }

        /** The last module with this artifactId, or null. */
        ModuleInfo last(String artifactId) {
            List<ModuleInfo> l = byArtifactId.get(artifactId);
            return l == null ? null : l.get(l.size() - 1);
        }
    }

    private volatile ModuleIndex moduleIndex;

    private ModuleIndex moduleIndex(List<ModuleInfo> allModules) {
        ModuleIndex index = moduleIndex;
        if (index == null || index.source != allModules || index.size != allModules.size()) {
            index = new ModuleIndex(allModules);
            moduleIndex = index;
        }
        return index;
    }

    private void collectTransitiveReactorDeps(Set<String> result, List<ModuleInfo> allModules,
                                                Set<String> excludedDeps) {
        collectTransitiveReactorDeps(result, allModules, excludedDeps, false);
    }

    private void collectTransitiveReactorDeps(Set<String> result, List<ModuleInfo> allModules,
                                                Set<String> excludedDeps, boolean includeOptional) {
        ModuleIndex index = moduleIndex(allModules);

        // Track exclusions that apply to each module in the result set
        Map<String, Set<String>> activeExclusions = new HashMap<>();
        Set<String> skippedByExclusion = new HashSet<>();
        Queue<String> queue = new LinkedList<>(result);

        while (!queue.isEmpty()) {
            String current = queue.poll();
            ModuleInfo m = index.last(current);
            if (m == null) continue;

            Set<String> myExclusions = activeExclusions.getOrDefault(current, Set.of());
            Set<String> optionalDeps = m.getOptionalReactorDependencies();

            for (String dep : m.getReactorDependencies()) {
                if (!includeOptional && optionalDeps.contains(dep)) continue;
                if (myExclusions.contains(dep)) {
                    skippedByExclusion.add(dep);
                    continue;
                }

                if (result.add(dep)) {
                    // Propagate: parent's exclusions + this dep's declared exclusions
                    Set<String> depExclusions = new HashSet<>(myExclusions);
                    depExclusions.addAll(m.getReactorDependencyExclusionsFor(dep));
                    if (!depExclusions.isEmpty()) {
                        activeExclusions.put(dep, depExclusions);
                    }
                    queue.add(dep);
                }
            }
        }

        if (excludedDeps != null) {
            for (String s : skippedByExclusion) {
                if (!result.contains(s)) {
                    excludedDeps.add(s);
                }
            }
        }
    }

    private void scanExtensionJar(String jarPath, List<String> extensionArtifacts,
                                   Map<String, String> extensionDevProps, Set<String> deploymentGAVs) {
        Properties extProps = readExtensionProperties(jarPath);
        if (extProps == null) return;

        String extKey = parseGAFromM2Path(jarPath);
        if (extKey == null) return;
        if (extensionArtifacts.contains(extKey)) return;
        extensionArtifacts.add(extKey);

        String deploymentArtifact = extProps.getProperty("deployment-artifact");
        if (deploymentArtifact != null) {
            deploymentGAVs.add(deploymentArtifact);
        }

        StringBuilder packed = new StringBuilder();
        for (String propName : extProps.stringPropertyNames()) {
            packed.append(propName).append("=").append(extProps.getProperty(propName)).append("\n");
        }
        extensionDevProps.put(extKey, packed.toString());
    }

    private void collectPlatformProperties(Model model, Map<String, String> buildProps, List<ModuleInfo> modules) {
        if (model.getDependencyManagement() == null) return;
        for (Dependency dep : model.getDependencyManagement().getDependencies()) {
            if (!"properties".equals(dep.getType())) continue;
            if (!dep.getArtifactId().endsWith("-platform-properties")) continue;
            Path propsFile = localRepoDir
                    .resolve(dep.getGroupId().replace('.', '/'))
                    .resolve(dep.getArtifactId())
                    .resolve(dep.getVersion())
                    .resolve(dep.getArtifactId() + "-" + dep.getVersion() + ".properties");
            Properties props = new Properties();
            try {
                if (Files.exists(propsFile)) {
                    try (InputStream is = Files.newInputStream(propsFile)) {
                        props.load(is);
                    }
                } else {
                    // Not installed yet (e.g. first build): it comes from a module of this reactor
                    loadReactorPlatformProperties(dep, modules, props);
                }
            } catch (IOException e) {
                continue; // skip unreadable platform properties
            }
            for (String key : props.stringPropertyNames()) {
                if (key.startsWith("platform.")) {
                    buildProps.putIfAbsent(key, props.getProperty(key));
                }
            }
        }
    }

    /** Loads (and filters) the platform properties file that a reactor module publishes. */
    private void loadReactorPlatformProperties(Dependency dep, List<ModuleInfo> modules, Properties into)
            throws IOException {
        for (ModuleInfo m : modules) {
            if (m.getPlatformPropertiesFileName() == null
                    || !m.getGroupId().equals(dep.getGroupId())
                    || !m.getArtifactId().equals(dep.getArtifactId())) {
                continue;
            }
            for (ModuleInfo.ResourceDir rd : m.getResourceDirs()) {
                Path file = projectRoot.resolve(m.getBaseDir()).resolve(rd.directory())
                        .resolve(m.getPlatformPropertiesFileName());
                if (!Files.exists(file)) continue;
                String content = Files.readString(file);
                if (rd.filtering()) {
                    for (Map.Entry<String, String> e : m.getFilterProperties().entrySet()) {
                        content = content.replace("${" + e.getKey() + "}", e.getValue());
                    }
                }
                into.load(new java.io.StringReader(content));
                return;
            }
        }
    }

    private String parseGAFromM2Path(String jarPath) {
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

    /** Each jar is looked at by hundreds of modules; read it once. Values are shared, treat as read-only. */
    private final ConcurrentHashMap<String, Optional<Properties>> extensionPropertiesCache = new ConcurrentHashMap<>();

    private Properties readExtensionProperties(String jarPath) {
        return extensionPropertiesCache
                .computeIfAbsent(jarPath, p -> Optional.ofNullable(readExtensionPropertiesUncached(p)))
                .orElse(null);
    }

    private Properties readExtensionPropertiesUncached(String jarPath) {
        Path path = Path.of(jarPath);
        if (!Files.exists(path) || Files.isDirectory(path)) return null;
        try (JarFile jf = new JarFile(path.toFile())) {
            var entry = jf.getJarEntry("META-INF/quarkus-extension.properties");
            if (entry == null) return null;
            Properties props = new Properties();
            try (InputStream is = jf.getInputStream(entry)) {
                props.load(is);
            }
            return props;
        } catch (IOException e) {
            return null;
        }
    }

    private List<String> resolveDeploymentClasspath(Set<String> deploymentGAVs, ModuleInfo info,
                                                     Set<String> reactorGAs, List<ModuleInfo> allModules,
                                                     Set<String> excludedDeploymentGAs) {
        if (deploymentGAVs.isEmpty()) return List.of();

        List<org.apache.maven.model.Dependency> externalDeploymentDeps = new ArrayList<>();
        List<String> reactorDeploymentArtifactIds = new ArrayList<>();

        Set<String> excludedDeploymentArtifactIds = new LinkedHashSet<>();
        for (String ga : excludedDeploymentGAs) {
            String[] parts = ga.split(":");
            if (parts.length >= 2) {
                excludedDeploymentArtifactIds.add(parts[1]);
            }
        }

        for (String gav : deploymentGAVs) {
            String[] parts = gav.split(":");
            if (parts.length < 3) continue;
            String ga = parts[0] + ":" + parts[1];
            if (reactorGAs.contains(ga)) {
                reactorDeploymentArtifactIds.add(parts[1]);
            } else {
                org.apache.maven.model.Dependency dep = new org.apache.maven.model.Dependency();
                dep.setGroupId(parts[0]);
                dep.setArtifactId(parts[1]);
                dep.setVersion(parts[2]);
                dep.setScope("compile");
                for (String exclGA : excludedDeploymentGAs) {
                    String[] exclParts = exclGA.split(":");
                    if (exclParts.length >= 2) {
                        org.apache.maven.model.Exclusion exclusion = new org.apache.maven.model.Exclusion();
                        exclusion.setGroupId(exclParts[0]);
                        exclusion.setArtifactId(exclParts[1]);
                        dep.addExclusion(exclusion);
                    }
                }
                externalDeploymentDeps.add(dep);
            }
        }

        Set<String> runtimePaths = new LinkedHashSet<>(info.getCompileClasspath());
        runtimePaths.add(resolver.expectedArtifactPath(info.getGroupId(), info.getArtifactId(), info.getVersion()));
        Set<String> deploymentArtifactIds = new LinkedHashSet<>();
        for (String gav : deploymentGAVs) {
            String[] dp = gav.split(":");
            if (dp.length >= 2) {
                deploymentArtifactIds.add(dp[1]);
            }
        }
        Set<String> runtimeReactorDeps = new LinkedHashSet<>();
        for (String depId : info.getReactorDependencies()) {
            if (!deploymentArtifactIds.contains(depId)) {
                runtimeReactorDeps.add(depId);
            }
        }
        collectTransitiveReactorDeps(runtimeReactorDeps, allModules, new LinkedHashSet<>(), true);
        for (String depId : runtimeReactorDeps) {
            for (ModuleInfo m : moduleIndex(allModules).withArtifactId(depId)) {
                if ("pom".equals(m.getPackaging())) continue;
                runtimePaths.add(resolver.expectedArtifactPath(m.getGroupId(), m.getArtifactId(), m.getVersion()));
                runtimePaths.addAll(m.getCompileClasspath());
                break;
            }
        }
        List<String> deploymentOnly = new ArrayList<>();

        // Resolve external deployment deps via Aether
        if (!externalDeploymentDeps.isEmpty()) {
            List<DependencyResolver.ResolvedArtifact> resolved =
                    resolver.resolveCompileClasspath(externalDeploymentDeps, List.of());
            for (DependencyResolver.ResolvedArtifact art : resolved) {
                if (!runtimePaths.contains(art.filePath())) {
                    deploymentOnly.add(art.filePath());
                }
            }
        }

        // For reactor deployment modules, collect their classpaths directly
        // Reactor modules may be built against other versions of the same artifacts; like Maven, keep
        // the version already on the runtime or deployment classpath rather than adding a second one.
        Set<String> visited = new LinkedHashSet<>();
        Set<String> deploymentOnlySet = new HashSet<>(deploymentOnly);
        Set<String> seenKeys = ClasspathKeys.keysOf(runtimePaths);
        seenKeys.addAll(ClasspathKeys.keysOf(deploymentOnly));
        for (String artifactId : reactorDeploymentArtifactIds) {
            collectReactorModuleClasspath(artifactId, allModules, deploymentOnly, deploymentOnlySet,
                    runtimePaths, seenKeys, visited, excludedDeploymentArtifactIds);
        }

        return deploymentOnly;
    }

    /** {@code resultSet} mirrors {@code result} for O(1) membership tests. */
    private void collectReactorModuleClasspath(String artifactId, List<ModuleInfo> allModules,
                                                List<String> result, Set<String> resultSet,
                                                Set<String> exclude, Set<String> seenKeys,
                                                Set<String> visited, Set<String> excludedArtifactIds) {
        if (!visited.add(artifactId)) return;
        if (excludedArtifactIds.contains(artifactId)) return;
        for (ModuleInfo m : moduleIndex(allModules).withArtifactId(artifactId)) {
            if ("pom".equals(m.getPackaging())) continue;

            String jarPath = resolver.expectedArtifactPath(m.getGroupId(), m.getArtifactId(), m.getVersion());
            if (!exclude.contains(jarPath) && seenKeys.add(ClasspathKeys.of(jarPath)) && resultSet.add(jarPath)) {
                result.add(jarPath);
            }

            Set<String> optionalEntries = m.getOptionalClasspathEntries();
            for (String cp : m.getCompileClasspath()) {
                if (!exclude.contains(cp) && !resultSet.contains(cp)
                        && !optionalEntries.contains(cp) && seenKeys.add(ClasspathKeys.of(cp))) {
                    resultSet.add(cp);
                    result.add(cp);
                }
            }

            Set<String> optionalReactorDeps = m.getOptionalReactorDependencies();
            for (String depId : m.getReactorDependencies()) {
                if (!optionalReactorDeps.contains(depId)) {
                    Set<String> depExclusions = m.getReactorDependencyExclusionsFor(depId);
                    Set<String> mergedExclusions = excludedArtifactIds;
                    if (!depExclusions.isEmpty()) {
                        mergedExclusions = new HashSet<>(excludedArtifactIds);
                        mergedExclusions.addAll(depExclusions);
                    }
                    collectReactorModuleClasspath(depId, allModules, result, resultSet, exclude, seenKeys,
                            visited, mergedExclusions);
                }
            }
            break;
        }
    }

    /**
     * Rebuilds the manifest maven-jar-plugin would write: the entries maven-archiver adds by itself, the
     * {@code addDefault*Entries} ones, then the configured {@code manifestEntries}. The plugin may be configured
     * in {@code pluginManagement} only (the jar goal comes from the default lifecycle), at plugin level or in
     * an execution, so all of these are read, the most specific last.
     */
    private void extractManifestEntries(Model model, ModuleInfo info) {
        if (model.getBuild() == null) return;

        List<Plugin> jarPlugins = new ArrayList<>();
        if (model.getBuild().getPluginManagement() != null) {
            jarPlugins.addAll(model.getBuild().getPluginManagement().getPlugins());
        }
        jarPlugins.addAll(model.getBuild().getPlugins());
        jarPlugins.removeIf(plugin -> !"maven-jar-plugin".equals(plugin.getArtifactId()));
        if (jarPlugins.isEmpty() && !"jar".equals(model.getPackaging())) return;

        List<Xpp3Dom> configs = new ArrayList<>();
        String pluginVersion = null;
        for (Plugin plugin : jarPlugins) {
            if (plugin.getVersion() != null) pluginVersion = plugin.getVersion();
            if (plugin.getConfiguration() != null) configs.add((Xpp3Dom) plugin.getConfiguration());
            for (PluginExecution execution : plugin.getExecutions()) {
                if (("default-jar".equals(execution.getId()) || execution.getGoals().contains("jar"))
                        && execution.getConfiguration() != null) {
                    configs.add((Xpp3Dom) execution.getConfiguration());
                }
            }
        }

        boolean specificationEntries = false;
        boolean implementationEntries = false;
        // Sorted, like maven-archiver does with the configured manifestEntries.
        Map<String, String> configured = new java.util.TreeMap<>();
        for (Xpp3Dom config : configs) {
            Xpp3Dom archive = config.getChild("archive");
            if (archive == null) continue;
            Xpp3Dom manifest = archive.getChild("manifest");
            if (manifest != null) {
                specificationEntries = flag(manifest, "addDefaultSpecificationEntries", specificationEntries);
                implementationEntries = flag(manifest, "addDefaultImplementationEntries", implementationEntries);
            }
            Xpp3Dom entries = archive.getChild("manifestEntries");
            if (entries == null) continue;
            for (Xpp3Dom entry : entries.getChildren()) {
                if (entry.getValue() != null) {
                    configured.put(entry.getName(), entry.getValue());
                }
            }
        }

        Map<String, String> manifestEntries = new LinkedHashMap<>();
        if (pluginVersion != null) {
            manifestEntries.put("Created-By", "Maven JAR Plugin " + pluginVersion);
        }
        // maven-archiver 3.6.4+ (maven-jar-plugin 3.5+) also records the Java release the module targets.
        String release = javaRelease(model);
        if (release != null && isAtLeast(pluginVersion, 3, 5)) {
            manifestEntries.put("Java-Version", release);
        }
        manifestEntries.put("Build-Jdk-Spec", System.getProperty("java.specification.version"));
        String title = model.getName() != null ? model.getName() : model.getArtifactId();
        if (specificationEntries) {
            manifestEntries.put("Specification-Title", title);
            manifestEntries.put("Specification-Version", specificationVersion(model.getVersion()));
        }
        if (implementationEntries) {
            manifestEntries.put("Implementation-Title", title);
            manifestEntries.put("Implementation-Version", model.getVersion());
            if (model.getOrganization() != null && model.getOrganization().getName() != null) {
                manifestEntries.put("Implementation-Vendor", model.getOrganization().getName());
            }
        }
        manifestEntries.putAll(configured);
        // An unresolved placeholder (e.g. a value computed by a Maven extension) is not worth writing out.
        manifestEntries.values().removeIf(v -> v == null || v.contains("${"));
        info.setManifestEntries(manifestEntries);
    }

    private static String javaRelease(Model model) {
        Properties props = model.getProperties();
        if (props == null) return null;
        for (String name : List.of("maven.compiler.release", "maven.compiler.target")) {
            String value = props.getProperty(name);
            if (value != null && !value.isBlank() && !value.contains("${")) return value.trim();
        }
        return null;
    }

    private static boolean isAtLeast(String version, int major, int minor) {
        if (version == null) return false;
        Matcher m = Pattern.compile("^(\\d+)\\.(\\d+)").matcher(version);
        if (!m.find()) return false;
        int maj = Integer.parseInt(m.group(1));
        int min = Integer.parseInt(m.group(2));
        return maj > major || (maj == major && min >= minor);
    }

    private static boolean flag(Xpp3Dom parent, String name, boolean current) {
        Xpp3Dom child = parent.getChild(name);
        return child != null && child.getValue() != null ? Boolean.parseBoolean(child.getValue().trim()) : current;
    }

    /** maven-archiver's Specification-Version: major.minor of the project version. */
    private static String specificationVersion(String version) {
        Matcher m = Pattern.compile("^(\\d+)(?:\\.(\\d+))?").matcher(version);
        return m.find() ? m.group(1) + "." + (m.group(2) != null ? m.group(2) : "0") : version;
    }

    private boolean hasJavaFiles(Path dir) {
        try (var stream = Files.walk(dir)) {
            return stream.anyMatch(p -> p.toString().endsWith(".java"));
        } catch (Exception e) {
            return false;
        }
    }

    private boolean hasKotlinFiles(Path dir) {
        try (var stream = Files.walk(dir)) {
            return stream.anyMatch(p -> p.toString().endsWith(".kt"));
        } catch (Exception e) {
            return false;
        }
    }

    /** Marks, while the compiler configuration is being read, that an empty {@code <release>} turned --release off. */
    private static final String RELEASE_DISABLED = "<release-disabled>";

    private void extractCompilerConfig(Model model, ModuleInfo info, Set<String> reactorGAs) {
        List<String> compilerArgs = new ArrayList<>();
        List<String> testCompilerArgs = new ArrayList<>();
        List<String> annotationProcessorPaths = new ArrayList<>();
        List<String> testAnnotationProcessorPaths = new ArrayList<>();
        List<String> reactorApArtifactIds = new ArrayList<>();
        // The expected (installed-layout) jar paths of processors that are reactor modules: built in this run, so
        // they may legitimately not exist yet, unlike the ones Aether resolved from the repository.
        Set<String> reactorApPaths = new HashSet<>();

        List<Dependency> managedDeps = model.getDependencyManagement() != null
                ? model.getDependencyManagement().getDependencies() : List.of();
        String projectVersion = info.getVersion();

        if (model.getBuild() != null && model.getBuild().getPluginManagement() != null) {
            extractCompilerConfigFromPlugins(
                    model.getBuild().getPluginManagement().getPlugins(),
                    compilerArgs, testCompilerArgs, annotationProcessorPaths, testAnnotationProcessorPaths, managedDeps,
                    reactorGAs, projectVersion, reactorApArtifactIds, reactorApPaths);
        }

        if (model.getBuild() != null) {
            extractCompilerConfigFromPlugins(model.getBuild().getPlugins(),
                    compilerArgs, testCompilerArgs, annotationProcessorPaths, testAnnotationProcessorPaths, managedDeps,
                    reactorGAs, projectVersion, reactorApArtifactIds, reactorApPaths);
        }

        Properties props = model.getProperties();
        finishCompilerArgs(compilerArgs, props);
        finishCompilerArgs(testCompilerArgs, props);

        info.setCompilerArgs(compilerArgs);
        info.setTestCompilerArgs(testCompilerArgs);
        info.setAnnotationProcessorPaths(annotationProcessorPaths);
        info.setDeclaredAnnotationProcessorPaths(new ArrayList<>(annotationProcessorPaths));
        info.setApCacheable(checkApCacheable(annotationProcessorPaths, reactorApPaths, info.getArtifactId()));
        info.setTestAnnotationProcessorPaths(testAnnotationProcessorPaths);
        info.setDeclaredTestAnnotationProcessorPaths(new ArrayList<>(testAnnotationProcessorPaths));
        info.setTestApCacheable(checkApCacheable(testAnnotationProcessorPaths, reactorApPaths, info.getArtifactId()));
        for (String apArtifactId : reactorApArtifactIds) {
            if (!info.getReactorDependencies().contains(apArtifactId)) {
                info.getReactorDependencies().add(apArtifactId);
            }
        }
    }

    /** Applies the release/source/target properties and the default arguments to what the plugin config gave. */
    private static void finishCompilerArgs(List<String> compilerArgs, Properties props) {
        String releaseProperty = props != null ? props.getProperty("maven.compiler.release") : null;
        boolean releaseDisabled = compilerArgs.remove(RELEASE_DISABLED);
        boolean hasRelease = compilerArgs.contains("--release")
                || (!releaseDisabled && releaseProperty != null && !releaseProperty.isBlank());
        if (hasRelease) {
            for (int i = compilerArgs.size() - 2; i >= 0; i--) {
                if (compilerArgs.get(i).equals("-source") || compilerArgs.get(i).equals("-target")) {
                    compilerArgs.remove(i + 1);
                    compilerArgs.remove(i);
                }
            }
            if (!compilerArgs.contains("--release")) {
                compilerArgs.add("--release");
                compilerArgs.add(releaseProperty);
            }
        } else {
            boolean hasVersionFlag = compilerArgs.stream()
                    .anyMatch(a -> a.equals("-source") || a.equals("-target"));
            if (!hasVersionFlag) {
                String source = props != null ? props.getProperty("maven.compiler.source") : null;
                String target = props != null ? props.getProperty("maven.compiler.target") : null;
                if (source != null && !source.isBlank()) {
                    compilerArgs.add("-source");
                    compilerArgs.add(source);
                }
                if (target != null && !target.isBlank()) {
                    compilerArgs.add("-target");
                    compilerArgs.add(target);
                }
            }
        }

        if (compilerArgs.isEmpty()) {
            compilerArgs.add("-parameters");
        }
    }

    /**
     * Whether the processors are the Quarkus extension processor and nothing else with a processor service, so the
     * classloader can be shared. Every processor jar that is not a reactor output was resolved from the local
     * repository by Aether, so a missing or unreadable one means the resolution failed: that is recorded as an
     * unresolved artifact (generation then fails, naming the jar and the module) rather than read as "not a
     * processor". A reactor processor's jar is built in this very run and may not exist yet: it is not required.
     */
    private boolean checkApCacheable(List<String> apPaths, Set<String> reactorApPaths, String moduleArtifactId) {
        if (apPaths.isEmpty()) return false;
        boolean foundQuarkusProcessor = false;
        boolean otherProcessor = false;
        for (String path : apPaths) {
            boolean reactor = reactorApPaths.contains(path);
            java.io.File file = new java.io.File(path);
            if (!reactor) {
                if (!file.isFile()) {
                    resolver.recordUnusableJar(path, moduleArtifactId,
                            "the annotation processor jar does not exist in the local repository");
                    continue;
                }
                if (!file.canRead()) {
                    resolver.recordUnusableJar(path, moduleArtifactId, "the annotation processor jar is not readable");
                    continue;
                }
            }
            if (otherProcessor) continue; // the remaining jars are still checked above, but need not be opened
            String name = file.getName().toLowerCase();
            if (name.startsWith("quarkus-extension-processor-")) {
                foundQuarkusProcessor = true;
                continue;
            }
            if (reactor && !file.isFile()) {
                continue; // not built yet, nothing to look into
            }
            try (java.util.jar.JarFile jar = new java.util.jar.JarFile(file)) {
                if (jar.getEntry("META-INF/services/javax.annotation.processing.Processor") != null) {
                    otherProcessor = true;
                }
            } catch (Exception e) {
                if (!reactor) {
                    resolver.recordUnusableJar(path, moduleArtifactId,
                            "the annotation processor jar cannot be read as a jar (" + e + ")");
                }
            }
        }
        return foundQuarkusProcessor && !otherProcessor;
    }


    /**
     * Reads the compiler plugin's configuration. The plugin-level configuration applies to both compilations,
     * an execution's only to its own: {@code compilerArgs} gets what the main compile uses, {@code
     * testCompilerArgs} what the test compile uses. An execution that is neither (no compile goal and not a
     * default-compile one) counts for both.
     */
    private void extractCompilerConfigFromPlugins(List<Plugin> plugins,
                                                   List<String> compilerArgs,
                                                   List<String> testCompilerArgs,
                                                   List<String> mainApPaths,
                                                   List<String> testApPaths,
                                                   List<Dependency> managedDeps,
                                                   Set<String> reactorGAs,
                                                   String projectVersion,
                                                   List<String> reactorApArtifactIds,
                                                   Set<String> reactorApPaths) {
        for (Plugin plugin : plugins) {
            if (!"maven-compiler-plugin".equals(plugin.getArtifactId())) {
                continue;
            }
            Xpp3Dom config = (Xpp3Dom) plugin.getConfiguration();
            if (config != null) {
                extractCompilerArgs(config, compilerArgs);
                extractCompilerArgs(config, testCompilerArgs);
                // plugin-level processors apply to both the main and the test compilation
                List<String> declared = extractAnnotationProcessorPaths(config, managedDeps,
                        reactorGAs, projectVersion, reactorApArtifactIds, reactorApPaths);
                if (declared != null) {
                    mainApPaths.addAll(declared);
                    testApPaths.addAll(declared);
                }
            }

            if (plugin.getExecutions() != null) {
                for (PluginExecution exec : plugin.getExecutions()) {
                    Xpp3Dom execConfig = (Xpp3Dom) exec.getConfiguration();
                    if (execConfig == null) continue;
                    boolean test = isTestCompileExecution(exec);
                    boolean main = isMainCompileExecution(exec);
                    if (main || !test) extractCompilerArgs(execConfig, compilerArgs);
                    if (test || !main) extractCompilerArgs(execConfig, testCompilerArgs);
                    List<String> declared = extractAnnotationProcessorPaths(execConfig, managedDeps,
                            reactorGAs, projectVersion, reactorApArtifactIds, reactorApPaths);
                    if (declared == null) continue;
                    // An execution's own configuration replaces the plugin-level one, as in Maven.
                    if (main || !test) {
                        mainApPaths.clear();
                        mainApPaths.addAll(declared);
                    }
                    if (test || !main) {
                        testApPaths.clear();
                        testApPaths.addAll(declared);
                    }
                }
            }
        }
    }

    private static boolean isMainCompileExecution(PluginExecution exec) {
        return exec.getGoals().contains("compile") || (exec.getId() != null && exec.getId().equals("default-compile"));
    }

    private static boolean isTestCompileExecution(PluginExecution exec) {
        return exec.getGoals().contains("testCompile")
                || (exec.getId() != null && exec.getId().equals("default-testCompile"));
    }

    private void extractCompilerArgs(Xpp3Dom config, List<String> compilerArgs) {
        Xpp3Dom releaseNode = config.getChild("release");
        if (releaseNode != null && releaseNode.getValue() != null && !releaseNode.getValue().isBlank()) {
            if (!compilerArgs.contains(RELEASE_DISABLED) && !compilerArgs.contains("--release")) {
                compilerArgs.add("--release");
                compilerArgs.add(releaseNode.getValue());
            }
        } else {
            if (releaseNode != null && !compilerArgs.contains(RELEASE_DISABLED)) {
                // An empty <release> turns --release off, and the maven.compiler.release property no longer
                // applies (a module needs this to use --add-exports); -source/-target are used instead.
                int i = compilerArgs.indexOf("--release");
                if (i >= 0) {
                    compilerArgs.remove(i + 1);
                    compilerArgs.remove(i);
                }
                compilerArgs.add(RELEASE_DISABLED);
            }
            Xpp3Dom sourceNode = config.getChild("source");
            Xpp3Dom targetNode = config.getChild("target");
            if (sourceNode != null && sourceNode.getValue() != null && !sourceNode.getValue().isBlank()) {
                if (!compilerArgs.contains("-source")) {
                    compilerArgs.add("-source");
                    compilerArgs.add(sourceNode.getValue());
                }
            }
            if (targetNode != null && targetNode.getValue() != null && !targetNode.getValue().isBlank()) {
                if (!compilerArgs.contains("-target")) {
                    compilerArgs.add("-target");
                    compilerArgs.add(targetNode.getValue());
                }
            }
        }

        Xpp3Dom parametersNode = config.getChild("parameters");
        if (parametersNode != null && "true".equals(parametersNode.getValue())) {
            if (!compilerArgs.contains("-parameters")) {
                compilerArgs.add("-parameters");
            }
        }

        Xpp3Dom argsNode = config.getChild("compilerArgs");
        if (argsNode != null) {
            for (Xpp3Dom arg : argsNode.getChildren()) {
                if (arg.getValue() != null && !arg.getValue().isBlank()) {
                    if (!compilerArgs.contains(arg.getValue())) {
                        compilerArgs.add(arg.getValue());
                    }
                }
            }
        }
    }

    /** The processors declared by this configuration, or null if it has no annotationProcessorPaths. */
    private List<String> extractAnnotationProcessorPaths(Xpp3Dom config,
                                                         List<Dependency> managedDeps,
                                                         Set<String> reactorGAs,
                                                         String projectVersion,
                                                         List<String> reactorApArtifactIds,
                                                         Set<String> reactorApPaths) {
        Xpp3Dom appNode = config.getChild("annotationProcessorPaths");
        if (appNode == null) {
            return null;
        }
        List<String> annotationProcessorPaths = new ArrayList<>();
        for (Xpp3Dom pathEntry : appNode.getChildren()) {
            Xpp3Dom gidNode = pathEntry.getChild("groupId");
            Xpp3Dom aidNode = pathEntry.getChild("artifactId");
            Xpp3Dom verNode = pathEntry.getChild("version");
            if (gidNode != null && aidNode != null) {
                String ver = verNode != null ? verNode.getValue() : null;
                if (ver != null && ver.contains("${")) {
                    // A property the project doesn't define (it may be the imported BOM's, which isn't
                    // inherited): Maven's compiler plugin evaluates it to nothing and takes the managed version.
                    ver = null;
                }
                if (ver == null || ver.isBlank()) {
                    for (Dependency md : managedDeps) {
                        if (gidNode.getValue().equals(md.getGroupId())
                                && aidNode.getValue().equals(md.getArtifactId())) {
                            ver = md.getVersion();
                            break;
                        }
                    }
                }
                if ((ver == null || ver.isBlank())
                        && reactorGAs.contains(gidNode.getValue() + ":" + aidNode.getValue())) {
                    ver = projectVersion;
                }
                if (ver != null && !ver.isBlank()) {
                    if (reactorGAs.contains(gidNode.getValue() + ":" + aidNode.getValue())) {
                        String reactorPath = resolver.expectedArtifactPath(gidNode.getValue(), aidNode.getValue(), ver);
                        annotationProcessorPaths.add(reactorPath);
                        reactorApPaths.add(reactorPath);
                        reactorApArtifactIds.add(aidNode.getValue());
                    } else {
                        List<String> resolved = resolver.resolveAnnotationProcessorPath(
                                gidNode.getValue(), aidNode.getValue(), ver,
                                managedDeps);
                        annotationProcessorPaths.addAll(resolved);
                    }
                }
            }
        }

        return annotationProcessorPaths;
    }

    private void resolveReactorAnnotationProcessorClasspaths(List<ModuleInfo> modules, Set<String> reactorGAs) {
        Map<String, ModuleInfo> byArtifactId = new LinkedHashMap<>();
        for (ModuleInfo m : modules) {
            byArtifactId.put(m.getArtifactId(), m);
        }
        Map<String, ModuleInfo> byExpectedPath = null;
        for (ModuleInfo info : modules) {
            if (!info.getDeclaredAnnotationProcessorPaths().isEmpty()) {
                info.setAnnotationProcessorPaths(new ArrayList<>(info.getDeclaredAnnotationProcessorPaths()));
            }
            if (!info.getDeclaredTestAnnotationProcessorPaths().isEmpty()) {
                info.setTestAnnotationProcessorPaths(new ArrayList<>(info.getDeclaredTestAnnotationProcessorPaths()));
            }
            if (byExpectedPath == null && !(info.getAnnotationProcessorPaths().isEmpty()
                    && info.getTestAnnotationProcessorPaths().isEmpty())) {
                byExpectedPath = new HashMap<>();
                for (ModuleInfo m : modules) {
                    // first module wins, as the former linear scan stopped at the first match
                    byExpectedPath.putIfAbsent(
                            resolver.expectedArtifactPath(m.getGroupId(), m.getArtifactId(), m.getVersion()), m);
                }
            }
            List<String> expanded = expandReactorProcessors(info.getAnnotationProcessorPaths(), byExpectedPath, byArtifactId);
            if (expanded != null) info.setAnnotationProcessorPaths(expanded);
            expanded = expandReactorProcessors(info.getTestAnnotationProcessorPaths(), byExpectedPath, byArtifactId);
            if (expanded != null) info.setTestAnnotationProcessorPaths(expanded);
        }
    }

    /** The paths plus the classpaths of the reactor processors among them, or null if nothing was added. */
    private List<String> expandReactorProcessors(List<String> apPaths, Map<String, ModuleInfo> byExpectedPath,
                                                 Map<String, ModuleInfo> byArtifactId) {
        if (apPaths.isEmpty()) return null;
        List<String> expanded = new ArrayList<>();
        for (String path : apPaths) {
            expanded.add(path);
            ModuleInfo m = byExpectedPath.get(path);
            if (m != null) {
                for (String cp : m.getCompileClasspath()) {
                    if (!expanded.contains(cp) && !apPaths.contains(cp)) {
                        expanded.add(cp);
                    }
                }
                for (String depId : m.getReactorDependencies()) {
                    ModuleInfo dep = byArtifactId.get(depId);
                    if (dep != null) {
                        String depPath = resolver.expectedArtifactPath(dep.getGroupId(), dep.getArtifactId(), dep.getVersion());
                        if (!expanded.contains(depPath) && !apPaths.contains(depPath)) {
                            expanded.add(depPath);
                        }
                    }
                }
            }
        }
        return expanded.size() > apPaths.size() ? expanded : null;
    }

    private void resolveDependencies(Model model, ModuleInfo info, Set<String> reactorGAs,
                                     List<String> resolveTimings) {
        if (model.getDependencies() == null || model.getDependencies().isEmpty()) {
            return;
        }
        int transfersBefore = resolver.getTransferCount();
        long resStart = System.currentTimeMillis();

        Map<String, String> managedVersions = new LinkedHashMap<>();
        if (model.getDependencyManagement() != null && model.getDependencyManagement().getDependencies() != null) {
            for (Dependency md : model.getDependencyManagement().getDependencies()) {
                if (md.getVersion() != null && !md.getVersion().isBlank()) {
                    managedVersions.put(md.getGroupId() + ":" + md.getArtifactId(), md.getVersion());
                }
            }
        }

        List<Dependency> externalDeps = new ArrayList<>();
        List<Dependency> testExternalDeps = new ArrayList<>();
        boolean hasTestSources = info.isHasTestJavaSources() || info.isHasTestKotlinSources();
        for (Dependency dep : model.getDependencies()) {
            String scope = dep.getScope() != null ? dep.getScope() : "compile";
            String ga = dep.getGroupId() + ":" + dep.getArtifactId();
            if (("compile".equals(scope) || "provided".equals(scope)) && reactorGAs.contains(ga)) {
                info.getReactorDependencies().add(dep.getArtifactId());
                if ("true".equals(dep.getOptional())) {
                    info.getOptionalReactorDependencies().add(dep.getArtifactId());
                }
                if (dep.getExclusions() != null) {
                    for (org.apache.maven.model.Exclusion excl : dep.getExclusions()) {
                        String exclGA = excl.getGroupId() + ":" + excl.getArtifactId();
                        if (reactorGAs.contains(exclGA)) {
                            info.addReactorDependencyExclusion(dep.getArtifactId(), excl.getArtifactId());
                        }
                    }
                }
                continue;
            }
            if (reactorGAs.contains(ga)) {
                if (hasTestSources && "test".equals(scope)) {
                    String type = dep.getType() != null ? dep.getType() : "jar";
                    if ("pom".equals(type)) {
                        info.getBuildOrderReactorDependencies().add(dep.getArtifactId());
                    } else if ("test-jar".equals(type)) {
                        info.getTestJarReactorDependencies().add(dep.getArtifactId());
                    } else {
                        info.getTestReactorDependencies().add(dep.getArtifactId());
                    }
                }
                continue;
            }
            String version = dep.getVersion();
            if (version == null || version.isBlank()) {
                version = managedVersions.get(ga);
            }
            if (version != null && !version.isBlank()) {
                if (dep.getVersion() == null || dep.getVersion().isBlank()) {
                    dep.setVersion(version);
                }
                if (!"test".equals(scope)) {
                    externalDeps.add(dep);
                }
                if (hasTestSources) {
                    testExternalDeps.add(dep);
                }
            }
        }

        List<Dependency> managedDeps = model.getDependencyManagement() != null
                ? model.getDependencyManagement().getDependencies() : List.of();

        // Compute test-only deps (not already in compile classpath)
        Set<String> compileKeys = new HashSet<>();
        for (Dependency dep : externalDeps) {
            compileKeys.add(dependencyKey(dep));
        }
        List<Dependency> testOnlyDeps = new ArrayList<>();
        for (Dependency dep : testExternalDeps) {
            String key = dependencyKey(dep);
            if (!compileKeys.contains(key)) {
                testOnlyDeps.add(dep);
            }
        }

        if (externalDeps.isEmpty() && testOnlyDeps.isEmpty()) {
            return;
        }

        long prepElapsed = System.currentTimeMillis() - resStart;

        long compileElapsed = 0;
        if (!externalDeps.isEmpty()) {
            long t0 = System.currentTimeMillis();
            List<DependencyResolver.ResolvedArtifact> resolved =
                    resolver.resolveCompileClasspath(externalDeps, managedDeps);
            compileElapsed = System.currentTimeMillis() - t0;

            List<String> externalClasspath = new ArrayList<>();
            for (DependencyResolver.ResolvedArtifact art : resolved) {
                externalClasspath.add(art.filePath());
            }
            info.setCompileClasspath(externalClasspath);

            boolean hasOptional = externalDeps.stream().anyMatch(d -> "true".equals(d.getOptional()));
            if (hasOptional) {
                List<Dependency> requiredDeps = externalDeps.stream()
                        .filter(d -> !"true".equals(d.getOptional()))
                        .toList();
                Set<String> requiredPaths;
                if (requiredDeps.isEmpty()) {
                    requiredPaths = Set.of();
                } else {
                    requiredPaths = resolver.resolveCompileClasspath(requiredDeps, managedDeps).stream()
                            .map(DependencyResolver.ResolvedArtifact::filePath)
                            .collect(Collectors.toSet());
                }
                Set<String> optionalPaths = new LinkedHashSet<>();
                for (String path : externalClasspath) {
                    if (!requiredPaths.contains(path)) {
                        optionalPaths.add(path);
                    }
                }
                info.setOptionalClasspathEntries(optionalPaths);
            }
        }

        long testElapsed = 0;
        if (hasTestSources && !testOnlyDeps.isEmpty()) {
            long t2 = System.currentTimeMillis();
            List<DependencyResolver.ResolvedArtifact> testResolved =
                    resolver.resolveTestClasspath(testOnlyDeps, managedDeps);
            List<String> testClasspath = new ArrayList<>();
            for (DependencyResolver.ResolvedArtifact art : testResolved) {
                testClasspath.add(art.filePath());
            }
            info.setTestCompileClasspath(testClasspath);
            testElapsed = System.currentTimeMillis() - t2;
        }

        long total = System.currentTimeMillis() - resStart;
        int transfersThisModule = resolver.getTransferCount() - transfersBefore;
        if (total > 500) {
            resolveTimings.add(info.getArtifactId()
                    + " total=" + total + "ms prep=" + prepElapsed
                    + "ms compile=" + compileElapsed + "ms test=" + testElapsed + "ms"
                    + " extDeps=" + externalDeps.size()
                    + " testOnlyDeps=" + testOnlyDeps.size()
                    + " managed=" + managedDeps.size()
                    + " transfers=" + transfersThisModule);
        }
    }

    /** Dependency identity for the compile-vs-test comparison: g:a:type[:classifier]. */
    private static String dependencyKey(Dependency dep) {
        String key = dep.getGroupId() + ":" + dep.getArtifactId()
                + ":" + (dep.getType() != null ? dep.getType() : "jar");
        String classifier = dep.getClassifier();
        return classifier == null || classifier.isEmpty() ? key : key + ":" + classifier;
    }

    private String resolveGroupId(Model model) {
        if (model.getGroupId() != null) {
            return model.getGroupId();
        }
        if (model.getParent() != null) {
            return model.getParent().getGroupId();
        }
        return "unknown";
    }

    private String resolveVersion(Model model) {
        if (model.getVersion() != null) {
            return model.getVersion();
        }
        if (model.getParent() != null) {
            return model.getParent().getVersion();
        }
        return "0.0.0";
    }
}
