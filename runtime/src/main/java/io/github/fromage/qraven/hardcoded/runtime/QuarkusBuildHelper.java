package io.github.fromage.qraven.hardcoded.runtime;

import io.github.fromage.qraven.hardcoded.LocalRepository;
import java.io.StringReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Consumer;

import io.quarkus.bootstrap.app.CuratedApplication;
import io.quarkus.bootstrap.app.QuarkusBootstrap;
import io.quarkus.bootstrap.classloading.QuarkusClassLoader;
import io.quarkus.bootstrap.model.ApplicationModel;
import io.quarkus.bootstrap.model.ApplicationModelBuilder;
import io.quarkus.bootstrap.model.CapabilityContract;
import io.quarkus.maven.dependency.ArtifactKey;
import io.quarkus.maven.dependency.ResolvedDependencyBuilder;
import io.quarkus.paths.PathCollection;
import io.quarkus.paths.PathList;

public class QuarkusBuildHelper {

    /** Upper bound on substitutions for one value; only reachable through self-referencing properties. */
    private static final int MAX_EXPANSIONS = 1000;

    /**
     * Expands {@code ${name}} from system properties (missing ones become empty, resolved values are
     * re-expanded). Fails with the offending property name if expansion does not terminate.
     */
    public static String expandProperties(String val) {
        String resolved = val;
        int start;
        int count = 0;
        while ((start = resolved.indexOf("${")) >= 0) {
            int end = resolved.indexOf("}", start);
            if (end < 0) break;
            String propName = resolved.substring(start + 2, end);
            if (++count > MAX_EXPANSIONS) {
                throw new IllegalStateException("Cannot expand '" + val + "': property '" + propName
                        + "' appears to reference itself (more than " + MAX_EXPANSIONS + " substitutions)");
            }
            String propVal = System.getProperty(propName, "");
            resolved = resolved.substring(0, start) + propVal + resolved.substring(end + 1);
        }
        return resolved;
    }

    private static CuratedApplication bootstrap(ModuleBuild module, List<ModuleBuild> reactorDeps) throws Exception {
        ApplicationModelBuilder modelBuilder = new ApplicationModelBuilder();

        ResolvedDependencyBuilder appArtifact = ResolvedDependencyBuilder.newInstance()
                .setGroupId(module.groupId())
                .setArtifactId(module.artifactId())
                .setVersion(module.version())
                .setResolvedPaths(PathList.of(module.classesDir()))
                .setRuntimeCp()
                .setDeploymentCp();
        modelBuilder.setAppArtifact(appArtifact);

        Set<String> extensionGAs = new HashSet<>(module.runtimeExtensionArtifacts());
        Map<String, String> extensionProps = module.extensionDevProperties();

        for (String jarPath : module.resolvedClasspath()) {
            addRuntimeDep(jarPath, extensionGAs, extensionProps, modelBuilder);
        }

        addReactorDeps(module, reactorDeps, extensionGAs, extensionProps, modelBuilder, new HashSet<>());

        List<String> deploymentCp = ModuleBuild.resolvePaths(module.deploymentClasspath());
        for (String jarPath : deploymentCp) {
            GAV gav = parseGAVFromM2Path(jarPath);
            if (gav == null) continue;

            ArtifactKey key = ArtifactKey.of(gav.groupId, gav.artifactId, "", "jar");
            if (modelBuilder.hasDependency(key)) continue;

            ResolvedDependencyBuilder dep = ResolvedDependencyBuilder.newInstance()
                    .setGroupId(gav.groupId)
                    .setArtifactId(gav.artifactId)
                    .setVersion(gav.version)
                    .setResolvedPath(Path.of(jarPath))
                    .setDeploymentCp();

            modelBuilder.addDependency(dep);
        }

        addCodegenToolArtifacts(module, reactorDeps, deploymentCp, modelBuilder);

        var appModel = modelBuilder.build();

        String baseName = module.artifactId() + "-" + module.version();

        Properties buildSystemProps = new Properties();
        for (Map.Entry<String, String> e : module.quarkusBuildProperties().entrySet()) {
            String val = e.getValue();
            if (val.contains("${")) {
                // Resolve Maven-style property expressions from system properties
                String resolved = expandProperties(val);
                if (!resolved.isEmpty()) {
                    buildSystemProps.put(e.getKey(), resolved);
                }
            } else {
                buildSystemProps.put(e.getKey(), val);
            }
        }
        buildSystemProps.putIfAbsent("quarkus.build.base-name", baseName);

        return QuarkusBootstrap.builder()
                .setBaseClassLoader(QuarkusBuildHelper.class.getClassLoader())
                .setExistingModel(appModel)
                .setAppArtifact(appModel.getAppArtifact())
                .setProjectRoot(module.targetDir().getParent())
                .setTargetDirectory(module.targetDir())
                .setBaseName(baseName)
                .setOriginalBaseName(baseName)
                .setBuildSystemProperties(buildSystemProps)
                .setLocalProjectDiscovery(false)
                .setIsolateDeployment(true)
                .build()
                .bootstrap();
    }

    static void run(ModuleBuild module, List<ModuleBuild> reactorDeps) throws Exception {
        String id = module.artifactId();
        List<String> resolvedDeploymentCp = ModuleBuild.resolvePaths(module.deploymentClasspath());
        int missingBefore = 0;
        long minSize = Long.MAX_VALUE;
        String smallestJar = null;
        for (String cp : resolvedDeploymentCp) {
            Path p = Path.of(cp);
            if (!Files.exists(p)) {
                System.err.println("[quarkus-build] [" + id + "] PRE-BOOTSTRAP MISSING: " + cp);
                missingBefore++;
            } else {
                long size = Files.size(p);
                if (size < minSize) {
                    minSize = size;
                    smallestJar = cp;
                }
                if (size == 0) {
                    System.err.println("[quarkus-build] [" + id + "] ZERO-SIZE deployment JAR: " + cp);
                }
            }
        }
        if (missingBefore > 0) {
            System.err.println("[quarkus-build] [" + id + "] " + missingBefore + " deployment JARs missing BEFORE bootstrap!");
        }
        if (smallestJar != null) {
            System.err.println("[quarkus-build] [" + id + "] smallest deployment JAR: " + minSize + " bytes: " + smallestJar);
        }

        long t0 = System.currentTimeMillis();
        try (CuratedApplication app = bootstrap(module, reactorDeps)) {
            long t1 = System.currentTimeMillis();
            System.err.println("[quarkus-build] [" + id + "] bootstrap took " + (t1 - t0) + "ms");
            System.err.println("[quarkus-build] [" + id + "] bootstrap targetDir: " + app.getQuarkusBootstrap().getTargetDirectory());
            System.err.println("[quarkus-build] [" + id + "] bootstrap baseName: " + app.getQuarkusBootstrap().getBaseName());
            System.err.println("[quarkus-build] [" + id + "] appModel deps: " + app.getApplicationModel().getDependencies().size());
            System.err.println("[quarkus-build] [" + id + "] isolateDeployment: " + app.getQuarkusBootstrap().isIsolateDeployment());
            app.createAugmentor().createProductionApplication();
            long t2 = System.currentTimeMillis();
            System.err.println("[quarkus-build] [" + id + "] augmentation took " + (t2 - t1) + "ms, total " + (t2 - t0) + "ms");
            Path metricsFile = module.targetDir().resolve("build-metrics.json");
            Path quarkusApp = module.targetDir().resolve("quarkus-app");
            System.err.println("[quarkus-build] [" + id + "] SUCCESS: build-metrics.json="
                    + Files.exists(metricsFile) + ", quarkus-app=" + Files.isDirectory(quarkusApp));
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            boolean noArtifacts = e instanceof IllegalStateException
                    && e.getMessage() != null && e.getMessage().contains("No artifact results");
            System.err.println("[quarkus-build] [" + id + "] FAILED after " + elapsed + "ms: "
                    + (noArtifacts ? "No artifact results produced" : e));
            System.err.println("[quarkus-build] [" + id + "] classesDir exists: " + Files.isDirectory(module.classesDir()));
            System.err.println("[quarkus-build] [" + id + "] targetDir: " + module.targetDir());
            System.err.println("[quarkus-build] [" + id + "] deploymentCp count: " + resolvedDeploymentCp.size());
            int missing = 0;
            for (String cp : resolvedDeploymentCp) {
                Path p = Path.of(cp);
                if (!Files.exists(p)) {
                    System.err.println("[quarkus-build] [" + id + "] POST-FAIL MISSING: " + cp);
                    missing++;
                } else {
                    long size = Files.size(p);
                    if (size == 0) {
                        System.err.println("[quarkus-build] [" + id + "] POST-FAIL ZERO-SIZE: " + cp);
                    }
                }
            }
            if (missing > 0) {
                System.err.println("[quarkus-build] [" + id + "] " + missing + " deployment JARs missing POST-FAIL!");
            }
            Path metricsFile = module.targetDir().resolve("build-metrics.json");
            if (Files.exists(metricsFile)) {
                System.err.println("[quarkus-build] [" + id + "] build-metrics.json exists (" + Files.size(metricsFile) + " bytes)");
            } else {
                System.err.println("[quarkus-build] [" + id + "] build-metrics.json NOT found");
            }
            Path quarkusApp = module.targetDir().resolve("quarkus-app");
            System.err.println("[quarkus-build] [" + id + "] quarkus-app dir exists: " + Files.isDirectory(quarkusApp));
            e.printStackTrace(System.err);
            throw e;
        }
    }

    /**
     * Invokes the static code generation method reflectively and surfaces the real failure: an
     * {@link InvocationTargetException} has no message of its own, so callers (which print the message and
     * walk the cause chain) would otherwise show nothing useful. Errors are rethrown as is. The wrapper is
     * kept as a suppressed exception so the reflective frames stay in the stack trace.
     */
    public static void invokeCodegen(Method method, Object... args) throws Exception {
        try {
            method.invoke(null, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause == null) {
                throw e;
            }
            cause.addSuppressed(e);
            if (cause instanceof Exception ex) {
                throw ex;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw e;
        }
    }

    static Path generateCode(ModuleBuild module, List<ModuleBuild> reactorDeps) throws Exception {
        Path generatedSourcesDir = module.targetDir().resolve("generated-sources");
        ClassLoader originalTccl = Thread.currentThread().getContextClassLoader();
        long t0 = System.currentTimeMillis();
        try (CuratedApplication app = bootstrap(module, reactorDeps)) {
            long t1 = System.currentTimeMillis();
            QuarkusClassLoader deploymentCl = app.createDeploymentClassLoader();
            long t2 = System.currentTimeMillis();
            Thread.currentThread().setContextClassLoader(deploymentCl);
            try {
                Class<?> codeGenerator = deploymentCl.loadClass("io.quarkus.deployment.CodeGenerator");
                Method initAndRun = codeGenerator.getMethod("initAndRun",
                        QuarkusClassLoader.class, PathCollection.class,
                        Path.class, Path.class,
                        Consumer.class, ApplicationModel.class, Properties.class, String.class,
                        boolean.class);

                Path sourceParent = module.sourceDir().getParent();
                PathCollection sourceParentDirs = PathList.of(sourceParent);
                Properties buildProps = new Properties();
                buildProps.putAll(module.quarkusBuildProperties());

                long t3 = System.currentTimeMillis();
                invokeCodegen(initAndRun, deploymentCl, sourceParentDirs,
                        generatedSourcesDir, module.targetDir(),
                        (Consumer<Path>) p -> {}, app.getApplicationModel(), buildProps,
                        "NORMAL", false);
                long t4 = System.currentTimeMillis();
                System.err.println("[timing] [" + module.artifactId() + "] generateCode breakdown: "
                        + "bootstrap=" + (t1 - t0) + "ms, createDeploymentCL=" + (t2 - t1)
                        + "ms, initAndRun=" + (t4 - t3) + "ms, total=" + (t4 - t0) + "ms");
            } finally {
                Thread.currentThread().setContextClassLoader(originalTccl);
                deploymentCl.close();
            }
        }
        return generatedSourcesDir;
    }

    static Path generateCodeTests(ModuleBuild module, List<ModuleBuild> reactorDeps) throws Exception {
        Path generatedTestSourcesDir = module.targetDir().resolve("generated-test-sources");
        ClassLoader originalTccl = Thread.currentThread().getContextClassLoader();
        long t0 = System.currentTimeMillis();
        try (CuratedApplication app = bootstrap(module, reactorDeps)) {
            long t1 = System.currentTimeMillis();
            QuarkusClassLoader deploymentCl = app.createDeploymentClassLoader();
            long t2 = System.currentTimeMillis();
            Thread.currentThread().setContextClassLoader(deploymentCl);
            try {
                Class<?> codeGenerator = deploymentCl.loadClass("io.quarkus.deployment.CodeGenerator");
                Method initAndRun = codeGenerator.getMethod("initAndRun",
                        QuarkusClassLoader.class, PathCollection.class,
                        Path.class, Path.class,
                        Consumer.class, ApplicationModel.class, Properties.class, String.class,
                        boolean.class);

                Path testSourceParent = module.testSourceDir().getParent();
                PathCollection sourceParentDirs = PathList.of(testSourceParent);
                Properties buildProps = new Properties();
                buildProps.putAll(module.quarkusBuildProperties());

                long t3 = System.currentTimeMillis();
                invokeCodegen(initAndRun, deploymentCl, sourceParentDirs,
                        generatedTestSourcesDir, module.targetDir(),
                        (Consumer<Path>) p -> {}, app.getApplicationModel(), buildProps,
                        "NORMAL", true);
                long t4 = System.currentTimeMillis();
                System.err.println("[timing] [" + module.artifactId() + "] generateCodeTests breakdown: "
                        + "bootstrap=" + (t1 - t0) + "ms, createDeploymentCL=" + (t2 - t1)
                        + "ms, initAndRun=" + (t4 - t3) + "ms, total=" + (t4 - t0) + "ms");
            } finally {
                Thread.currentThread().setContextClassLoader(originalTccl);
                deploymentCl.close();
            }
        }
        return generatedTestSourcesDir;
    }

    private static void addRuntimeDep(String jarPath, Set<String> extensionGAs,
            Map<String, String> extensionProps, ApplicationModelBuilder modelBuilder) throws Exception {
        GAV gav = parseGAVFromM2Path(jarPath);
        if (gav == null) return;

        ArtifactKey key = ArtifactKey.of(gav.groupId, gav.artifactId, "", "jar");
        if (modelBuilder.hasDependency(key)) return;

        ResolvedDependencyBuilder dep = ResolvedDependencyBuilder.newInstance()
                .setGroupId(gav.groupId)
                .setArtifactId(gav.artifactId)
                .setVersion(gav.version)
                .setResolvedPath(Path.of(jarPath))
                .setRuntimeCp()
                .setDeploymentCp();

        String ga = gav.groupId + ":" + gav.artifactId;
        if (extensionGAs.contains(ga)) {
            dep.setRuntimeExtensionArtifact();
            String packed = extensionProps.get(ga);
            if (packed != null) {
                Properties props = new Properties();
                props.load(new StringReader(packed.replace("\\n", "\n")));
                modelBuilder.handleExtensionProperties(props, dep.getKey());
                registerCapabilities(modelBuilder, dep, props);
            }
        }

        modelBuilder.addDependency(dep);
    }

    private static void registerCapabilities(ApplicationModelBuilder modelBuilder,
            ResolvedDependencyBuilder dep, Properties props) {
        String provides = props.getProperty("provides-capabilities");
        String requires = props.getProperty("requires-capabilities");
        if (provides != null || requires != null) {
            String coords = dep.getGroupId() + ":" + dep.getArtifactId() + ":"
                    + dep.getVersion();
            modelBuilder.addExtensionCapabilities(
                    CapabilityContract.of(coords, provides, requires));
        }
    }

    private static void addReactorDeps(ModuleBuild module, List<ModuleBuild> reactorDeps,
            Set<String> extensionGAs, Map<String, String> extensionProps,
            ApplicationModelBuilder modelBuilder, Set<String> visited) throws Exception {
        List<String> optionalDepIds = module.optionalModuleDependencyIds();
        for (ModuleBuild dep : reactorDeps) {
            if (!visited.add(dep.artifactId())) continue;
            if (!"jar".equals(dep.packaging())) continue;
            if (!dep.mainBuildSucceeded) continue;
            if (optionalDepIds.contains(dep.artifactId())) continue;

            ArtifactKey key = ArtifactKey.of(dep.groupId(), dep.artifactId(), "", "jar");
            if (!modelBuilder.hasDependency(key)) {
                ResolvedDependencyBuilder depBuilder = ResolvedDependencyBuilder.newInstance()
                        .setGroupId(dep.groupId())
                        .setArtifactId(dep.artifactId())
                        .setVersion(dep.version())
                        .setResolvedPath(dep.jarFile())
                        .setRuntimeCp()
                        .setDeploymentCp();

                String ga = dep.groupId() + ":" + dep.artifactId();
                if (extensionGAs.contains(ga)) {
                    depBuilder.setRuntimeExtensionArtifact();
                    String packed = extensionProps.get(ga);
                    if (packed != null) {
                        Properties props = new Properties();
                        props.load(new StringReader(packed.replace("\\n", "\n")));
                        modelBuilder.handleExtensionProperties(props, depBuilder.getKey());
                        registerCapabilities(modelBuilder, depBuilder, props);
                    }
                }

                modelBuilder.addDependency(depBuilder);
            }

            // also add transitive deps from reactor modules (excluding optional)
            Set<String> optional = dep.resolvedOptionalClasspathEntries();
            for (String cp : dep.resolvedClasspath()) {
                if (!optional.contains(cp)) {
                    addRuntimeDep(cp, extensionGAs, extensionProps, modelBuilder);
                }
            }

            addReactorDeps(dep, dep.getDependencies(), extensionGAs, extensionProps, modelBuilder, visited);
        }
    }

    private static void addCodegenToolArtifacts(ModuleBuild module, List<ModuleBuild> reactorDeps,
            List<String> deploymentCp, ApplicationModelBuilder modelBuilder) {
        String classifier = osClassifier();
        if (classifier == null) return;

        String m2 = LocalRepository.prefix();
        String protocVersion = module.protocVersion();
        String grpcVersion = module.grpcVersion();
        String quarkusGrpcVersion = module.quarkusGrpcVersion();

        if (protocVersion != null) {
            Path protocPath = Path.of(m2, "com/google/protobuf/protoc/" + protocVersion
                    + "/protoc-" + protocVersion + "-" + classifier + ".exe");
            if (Files.exists(protocPath)) {
                addToolArtifact(modelBuilder, "com.google.protobuf", "protoc",
                        protocVersion, classifier, "exe", protocPath);
            }
        }
        if (grpcVersion != null) {
            Path grpcPluginPath = Path.of(m2, "io/grpc/protoc-gen-grpc-java/" + grpcVersion
                    + "/protoc-gen-grpc-java-" + grpcVersion + "-" + classifier + ".exe");
            if (Files.exists(grpcPluginPath)) {
                addToolArtifact(modelBuilder, "io.grpc", "protoc-gen-grpc-java",
                        grpcVersion, classifier, "exe", grpcPluginPath);
            }
        }
        if (quarkusGrpcVersion != null) {
            Path quarkusPluginPath = Path.of(m2, "io/quarkus/quarkus-grpc-protoc-plugin/"
                    + quarkusGrpcVersion + "/quarkus-grpc-protoc-plugin-" + quarkusGrpcVersion
                    + "-shaded.jar");
            if (Files.exists(quarkusPluginPath)) {
                addToolArtifact(modelBuilder, "io.quarkus", "quarkus-grpc-protoc-plugin",
                        quarkusGrpcVersion, "shaded", "jar", quarkusPluginPath);
            }
        }
    }

    private static void addToolArtifact(ApplicationModelBuilder modelBuilder,
            String groupId, String artifactId, String version,
            String classifier, String type, Path path) {
        ArtifactKey key = ArtifactKey.of(groupId, artifactId, classifier, type);
        if (modelBuilder.hasDependency(key)) return;
        modelBuilder.addDependency(ResolvedDependencyBuilder.newInstance()
                .setGroupId(groupId)
                .setArtifactId(artifactId)
                .setVersion(version)
                .setClassifier(classifier)
                .setType(type)
                .setResolvedPath(path)
                .setDeploymentCp());
    }

    static String osClassifier() {
        String os = System.getProperty("os.name").toLowerCase();
        String arch = System.getProperty("os.arch").toLowerCase();
        String osName;
        if (os.contains("linux")) {
            osName = "linux";
        } else if (os.contains("mac") || os.contains("darwin")) {
            osName = "osx";
        } else if (os.contains("win")) {
            osName = "windows";
        } else {
            return null;
        }
        String archName;
        if ("amd64".equals(arch) || "x86_64".equals(arch)) {
            archName = "x86_64";
        } else if ("aarch64".equals(arch) || "arm64".equals(arch)) {
            archName = "aarch_64";
        } else {
            return null;
        }
        return osName + "-" + archName;
    }

    private record GAV(String groupId, String artifactId, String version) {}

    private static GAV parseGAVFromM2Path(String jarPath) {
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
        return new GAV(groupId, artifactId, version);
    }

}
