package io.github.fromage.qraven.hardcoded;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class ModuleInfo {

    private String groupId;
    private String artifactId;
    private String version;
    private String packaging = "jar";
    private Path baseDir;
    private Path pomFile;
    private List<String> compileClasspath = new ArrayList<>();
    private List<String> annotationProcessorPaths = new ArrayList<>();
    private List<String> compilerArgs = new ArrayList<>();
    private List<String> testCompilerArgs = new ArrayList<>();
    /** The {@link #getKey() keys} (groupId:artifactId) of the reactor modules this one depends on. */
    private List<String> reactorDependencies = new ArrayList<>();
    private boolean hasJavaSources;
    private boolean hasKotlinSources;
    private boolean hasTestJavaSources;
    private boolean hasTestKotlinSources;
    private List<String> testCompileClasspath = new ArrayList<>();
    private List<ResourceDir> resourceDirs = new ArrayList<>();
    private Map<String, String> filterProperties = new LinkedHashMap<>();
    private boolean needsJandexIndex;
    private Map<String, String> manifestEntries = new LinkedHashMap<>();
    private boolean hasProtobufSources;
    private boolean hasTestProtobufSources;
    private boolean protobufUsesGrpc;
    private boolean protobufUsesMutiny;
    private boolean hasAntlrSources;
    private boolean antlrVisitor;
    private boolean hasExtensionPlugin;
    private String platformPropertiesFileName;
    /** quarkus-platform-bom-maven-plugin:generate-platform-descriptor: its settings (lists comma-separated), empty if none. */
    private Map<String, String> platformDescriptor = new LinkedHashMap<>();
    private List<SourceGenerator> sourceGenerators = new ArrayList<>();
    private List<String> generatorPluginDependencies = new ArrayList<>();
    private List<String> generatorClasspath = new ArrayList<>();
    private List<String> addedSourceDirs = new ArrayList<>();
    private org.apache.maven.model.Model flattenedBomModel;
    private String extensionValidationSkipWhen;
    private Map<String, String> extensionDescriptorProperties = new LinkedHashMap<>();
    private String extensionProjectName;
    private String extensionProjectDescription;
    private String extensionScmUrl;
    private String extensionMinimumJavaVersion;
    private List<String> extensionModelDeps = new ArrayList<>();
    private List<String> extensionReactorGAs = new ArrayList<>();
    private List<String> extensionParentFirstArtifacts = new ArrayList<>();
    private List<String> extensionRunnerParentFirstArtifacts = new ArrayList<>();
    private List<String> extensionExcludedArtifacts = new ArrayList<>();
    private List<String> extensionLesserPriorityArtifacts = new ArrayList<>();
    private List<String> extensionConditionalDependencies = new ArrayList<>();
    private List<String> extensionConditionalDevDependencies = new ArrayList<>();
    private List<String> extensionDependencyCondition = new ArrayList<>();
    private List<String> extensionProvidesCapabilities = new ArrayList<>();
    private List<String> extensionRequiresCapabilities = new ArrayList<>();
    private boolean hasQuarkusBuildPlugin;
    private String quarkusBuildSkipWhen;
    private boolean hasGenerateCodeGoal;
    private boolean hasGenerateCodeTestsGoal;
    private String generateCodeSkipWhen;
    private Map<String, String> quarkusBuildProperties = new LinkedHashMap<>();
    private List<String> deploymentClasspath = new ArrayList<>();
    private List<String> runtimeExtensionArtifacts = new ArrayList<>();
    private Map<String, String> extensionDevProperties = new LinkedHashMap<>();
    private Set<String> optionalClasspathEntries = new LinkedHashSet<>();
    private Set<String> optionalReactorDependencies = new LinkedHashSet<>();
    private List<String> testReactorDependencies = new ArrayList<>();
    private List<String> testJarReactorDependencies = new ArrayList<>();
    /**
     * Reactor modules declared with {@code <type>pom</type>}: Maven resolves only their pom, so they are not on the
     * classpath (a project uses this to make the reactor build a module first) but they must be built before this one.
     */
    private List<String> buildOrderReactorDependencies = new ArrayList<>();
    private boolean apCacheable;
    private boolean hasCodeGenProviders;
    private boolean hasSisuPlugin;
    private List<ModuleServicesExecution> moduleServices = new ArrayList<>();
    private boolean hasTestJarGoal;
    private List<CopyResources> copyResources = new ArrayList<>();
    private String protocVersion;
    private String grpcVersion;
    private String quarkusGrpcVersion;
    private String formatterPluginVersion;
    private String spotlessPluginVersion;
    private boolean hasImpsortPlugin;
    private boolean hasSpotlessPlugin;
    private boolean hasEnforcerPlugin;
    private Map<String, String> allReactorExtensionDeployments = new LinkedHashMap<>();
    private Map<String, Set<String>> reactorDependencyExclusions = new LinkedHashMap<>();
    private List<String> kotlinCompilerPlugins = new ArrayList<>();
    private List<String> kotlinPluginOptions = new ArrayList<>();
    private String protobufProtocVersion;
    private String protobufGrpcPluginVersion;
    private String kotlinVersion;
    private String kotlinLanguageVersion;
    private String kotlinApiVersion;
    private String parentGroupId;
    private String parentArtifactId;
    /** Derived from the coordinates, so not part of the persisted state. */
    private transient String key;
    private transient String parentKey;
    private String projectName;
    private String projectDescription;
    /** The {@code prerequisites/maven} of the pom, the Maven version a maven-plugin requires. */
    private String projectMavenPrerequisite;
    private List<ShadeExecution> shadeExecutions = new ArrayList<>();
    private List<JarExecution> jarExecutions = new ArrayList<>();
    /**
     * The pom files the effective model was built from (own pom, parents, imported BOMs), with their content hash,
     * so incremental generation can tell whether this module's model could have changed.
     */
    private Map<String, String> inputPomHashes = new LinkedHashMap<>();
    /** The annotation processor paths as declared, before reactor processors' classpaths are added to them. */
    private List<String> declaredAnnotationProcessorPaths = new ArrayList<>();
    /** The annotation processor paths for the test compilation, which can differ from the main ones. */
    private List<String> testAnnotationProcessorPaths = new ArrayList<>();
    private List<String> declaredTestAnnotationProcessorPaths = new ArrayList<>();
    private boolean testApCacheable;

    /**
     * A module-services-plugin:generate execution, which writes META-INF/services files from the module-info.class
     * in classesDirectory (null: target/classes) into outputDirectory (null: target/classes).
     */
    public record ModuleServicesExecution(String id, String classesDirectory, String outputDirectory,
            List<String> excludeServices, String skip) {}

    /** A maven-resources-plugin:copy-resources execution: copies the resources into outputDirectory. */
    public record CopyResources(String id, String outputDirectory, List<ResourceDir> resources) {}

    public record ResourceDir(String directory, boolean filtering, String targetPath,
            List<String> includes, List<String> excludes) {
        public ResourceDir(String directory, boolean filtering, String targetPath) {
            this(directory, filtering, targetPath, List.of(), List.of());
        }
    }
    /** An exec-maven-plugin:java execution bound to generate-sources. */
    public record SourceGenerator(String mainClass, List<String> arguments, String skipWhen) {}

    public record ShadeExecution(String id, boolean attached, String classifier,
            List<String> includeArtifacts, List<ShadeFilter> filters, String mainClass) {}
    public record ShadeFilter(String artifact, List<String> excludes) {}
    /**
     * An extra maven-jar-plugin:jar execution with a classifier: it packages {@code classesDirectory} (which may
     * contain ${project.basedir} or ${project.build.directory}) into an attached {@code -classifier.jar}.
     */
    public record JarExecution(String id, String classifier, String classesDirectory,
            List<String> includes, List<String> excludes, boolean skipIfEmpty) {}

    public Map<String, String> getInputPomHashes() { return inputPomHashes; }
    public void setInputPomHashes(Map<String, String> v) { this.inputPomHashes = v; }

    public List<String> getDeclaredTestAnnotationProcessorPaths() { return declaredTestAnnotationProcessorPaths; }
    public void setDeclaredTestAnnotationProcessorPaths(List<String> v) { this.declaredTestAnnotationProcessorPaths = v; }

    public List<String> getTestAnnotationProcessorPaths() { return testAnnotationProcessorPaths; }
    public void setTestAnnotationProcessorPaths(List<String> v) { this.testAnnotationProcessorPaths = v; }
    public boolean isTestApCacheable() { return testApCacheable; }
    public void setTestApCacheable(boolean v) { this.testApCacheable = v; }

    public List<String> getDeclaredAnnotationProcessorPaths() { return declaredAnnotationProcessorPaths; }
    public void setDeclaredAnnotationProcessorPaths(List<String> v) { this.declaredAnnotationProcessorPaths = v; }

    public String getGroupId() { return groupId; }
    public void setGroupId(String groupId) { this.groupId = groupId; this.key = null; }

    public String getArtifactId() { return artifactId; }
    public void setArtifactId(String artifactId) { this.artifactId = artifactId; this.key = null; }

    /**
     * The identity of this module in the reactor, {@code groupId:artifactId}: the artifactId alone is not unique
     * (two groups can each have a module of that name), so every reactor graph (dependencies, parent, build
     * order, rebuild set) is keyed by this. Computed once, not persisted (derived from the two fields).
     */
    public String getKey() {
        String k = key;
        if (k == null) {
            key = k = groupId + ":" + artifactId;
        }
        return k;
    }

    /** The {@link #getKey() key} of the parent, or null if there is no parent. */
    public String getParentKey() {
        String k = parentKey;
        if (k == null && parentArtifactId != null) {
            parentKey = k = parentGroupId + ":" + parentArtifactId;
        }
        return k;
    }

    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }

    public String getPackaging() { return packaging; }
    public void setPackaging(String packaging) { this.packaging = packaging; }

    public Path getBaseDir() { return baseDir; }
    public void setBaseDir(Path baseDir) { this.baseDir = baseDir; }

    public Path getPomFile() { return pomFile; }
    public void setPomFile(Path pomFile) { this.pomFile = pomFile; }

    public List<String> getCompileClasspath() { return compileClasspath; }
    public void setCompileClasspath(List<String> compileClasspath) { this.compileClasspath = compileClasspath; }

    public List<String> getAnnotationProcessorPaths() { return annotationProcessorPaths; }
    public void setAnnotationProcessorPaths(List<String> annotationProcessorPaths) { this.annotationProcessorPaths = annotationProcessorPaths; }

    public List<String> getCompilerArgs() { return compilerArgs; }
    public void setCompilerArgs(List<String> compilerArgs) { this.compilerArgs = compilerArgs; }
    public List<String> getTestCompilerArgs() { return testCompilerArgs; }
    public void setTestCompilerArgs(List<String> testCompilerArgs) { this.testCompilerArgs = testCompilerArgs; }

    public List<String> getReactorDependencies() { return reactorDependencies; }
    public void setReactorDependencies(List<String> reactorDependencies) { this.reactorDependencies = reactorDependencies; }

    public boolean isHasJavaSources() { return hasJavaSources; }
    public void setHasJavaSources(boolean hasJavaSources) { this.hasJavaSources = hasJavaSources; }

    public boolean isHasKotlinSources() { return hasKotlinSources; }
    public void setHasKotlinSources(boolean hasKotlinSources) { this.hasKotlinSources = hasKotlinSources; }

    public boolean isHasTestJavaSources() { return hasTestJavaSources; }
    public void setHasTestJavaSources(boolean hasTestJavaSources) { this.hasTestJavaSources = hasTestJavaSources; }

    public boolean isHasTestKotlinSources() { return hasTestKotlinSources; }
    public void setHasTestKotlinSources(boolean hasTestKotlinSources) { this.hasTestKotlinSources = hasTestKotlinSources; }

    public List<String> getTestCompileClasspath() { return testCompileClasspath; }
    public void setTestCompileClasspath(List<String> testCompileClasspath) { this.testCompileClasspath = testCompileClasspath; }

    public List<ResourceDir> getResourceDirs() { return resourceDirs; }
    public void setResourceDirs(List<ResourceDir> resourceDirs) { this.resourceDirs = resourceDirs; }

    public Map<String, String> getFilterProperties() { return filterProperties; }
    public void setFilterProperties(Map<String, String> filterProperties) { this.filterProperties = filterProperties; }

    public boolean isNeedsJandexIndex() { return needsJandexIndex; }
    public void setNeedsJandexIndex(boolean needsJandexIndex) { this.needsJandexIndex = needsJandexIndex; }

    public Map<String, String> getManifestEntries() { return manifestEntries; }
    public void setManifestEntries(Map<String, String> manifestEntries) { this.manifestEntries = manifestEntries; }

    public boolean isHasProtobufSources() { return hasProtobufSources; }
    public void setHasProtobufSources(boolean hasProtobufSources) { this.hasProtobufSources = hasProtobufSources; }

    public boolean isHasTestProtobufSources() { return hasTestProtobufSources; }
    public void setHasTestProtobufSources(boolean hasTestProtobufSources) { this.hasTestProtobufSources = hasTestProtobufSources; }

    public boolean isProtobufUsesGrpc() { return protobufUsesGrpc; }
    public void setProtobufUsesGrpc(boolean protobufUsesGrpc) { this.protobufUsesGrpc = protobufUsesGrpc; }

    public boolean isProtobufUsesMutiny() { return protobufUsesMutiny; }
    public void setProtobufUsesMutiny(boolean protobufUsesMutiny) { this.protobufUsesMutiny = protobufUsesMutiny; }

    public boolean isHasAntlrSources() { return hasAntlrSources; }
    public void setHasAntlrSources(boolean hasAntlrSources) { this.hasAntlrSources = hasAntlrSources; }

    public boolean isAntlrVisitor() { return antlrVisitor; }
    public void setAntlrVisitor(boolean antlrVisitor) { this.antlrVisitor = antlrVisitor; }

    public List<SourceGenerator> getSourceGenerators() { return sourceGenerators; }
    public void setSourceGenerators(List<SourceGenerator> v) { this.sourceGenerators = v; }

    /** Plugin dependencies, as groupId:artifactId:version, of the exec-maven-plugin source generators. */
    public List<String> getGeneratorPluginDependencies() { return generatorPluginDependencies; }
    public void setGeneratorPluginDependencies(List<String> v) { this.generatorPluginDependencies = v; }

    /** Classpath of the source generators' plugin dependencies. */
    public List<String> getGeneratorClasspath() { return generatorClasspath; }
    public void setGeneratorClasspath(List<String> v) { this.generatorClasspath = v; }

    /** Source roots added by build-helper-maven-plugin:add-source; may contain ${project.build.directory}. */
    public List<String> getAddedSourceDirs() { return addedSourceDirs; }
    public void setAddedSourceDirs(List<String> v) { this.addedSourceDirs = v; }

    /** Name of the file under target/classes to publish as a "properties" artifact, or null. */
    public Map<String, String> getPlatformDescriptor() { return platformDescriptor; }
    public void setPlatformDescriptor(Map<String, String> v) { this.platformDescriptor = v; }
    public String getPlatformPropertiesFileName() { return platformPropertiesFileName; }
    public void setPlatformPropertiesFileName(String v) { this.platformPropertiesFileName = v; }

    /** Flattened BOM to install in place of this module's POM, or null. */
    public org.apache.maven.model.Model getFlattenedBomModel() { return flattenedBomModel; }
    public void setFlattenedBomModel(org.apache.maven.model.Model v) { this.flattenedBomModel = v; }

    public boolean isHasExtensionPlugin() { return hasExtensionPlugin; }
    public void setHasExtensionPlugin(boolean hasExtensionPlugin) { this.hasExtensionPlugin = hasExtensionPlugin; }

    public String getExtensionValidationSkipWhen() { return extensionValidationSkipWhen; }
    public void setExtensionValidationSkipWhen(String v) { this.extensionValidationSkipWhen = v; }

    public Map<String, String> getExtensionDescriptorProperties() { return extensionDescriptorProperties; }
    public void setExtensionDescriptorProperties(Map<String, String> extensionDescriptorProperties) { this.extensionDescriptorProperties = extensionDescriptorProperties; }

    public String getExtensionProjectName() { return extensionProjectName; }
    public void setExtensionProjectName(String extensionProjectName) { this.extensionProjectName = extensionProjectName; }

    public String getExtensionProjectDescription() { return extensionProjectDescription; }
    public void setExtensionProjectDescription(String extensionProjectDescription) { this.extensionProjectDescription = extensionProjectDescription; }

    public String getExtensionScmUrl() { return extensionScmUrl; }
    public void setExtensionScmUrl(String extensionScmUrl) { this.extensionScmUrl = extensionScmUrl; }

    public String getExtensionMinimumJavaVersion() { return extensionMinimumJavaVersion; }
    public void setExtensionMinimumJavaVersion(String extensionMinimumJavaVersion) { this.extensionMinimumJavaVersion = extensionMinimumJavaVersion; }

    public List<String> getExtensionModelDeps() { return extensionModelDeps; }
    public void setExtensionModelDeps(List<String> extensionModelDeps) { this.extensionModelDeps = extensionModelDeps; }

    public List<String> getExtensionReactorGAs() { return extensionReactorGAs; }
    public void setExtensionReactorGAs(List<String> extensionReactorGAs) { this.extensionReactorGAs = extensionReactorGAs; }

    public List<String> getExtensionParentFirstArtifacts() { return extensionParentFirstArtifacts; }
    public void setExtensionParentFirstArtifacts(List<String> v) { this.extensionParentFirstArtifacts = v; }

    public List<String> getExtensionRunnerParentFirstArtifacts() { return extensionRunnerParentFirstArtifacts; }
    public void setExtensionRunnerParentFirstArtifacts(List<String> v) { this.extensionRunnerParentFirstArtifacts = v; }

    public List<String> getExtensionExcludedArtifacts() { return extensionExcludedArtifacts; }
    public void setExtensionExcludedArtifacts(List<String> v) { this.extensionExcludedArtifacts = v; }

    public List<String> getExtensionLesserPriorityArtifacts() { return extensionLesserPriorityArtifacts; }
    public void setExtensionLesserPriorityArtifacts(List<String> v) { this.extensionLesserPriorityArtifacts = v; }
    public List<String> getExtensionConditionalDependencies() { return extensionConditionalDependencies; }
    public void setExtensionConditionalDependencies(List<String> v) { this.extensionConditionalDependencies = v; }
    public List<String> getExtensionConditionalDevDependencies() { return extensionConditionalDevDependencies; }
    public void setExtensionConditionalDevDependencies(List<String> v) { this.extensionConditionalDevDependencies = v; }
    public List<String> getExtensionDependencyCondition() { return extensionDependencyCondition; }
    public void setExtensionDependencyCondition(List<String> v) { this.extensionDependencyCondition = v; }

    public List<String> getExtensionProvidesCapabilities() { return extensionProvidesCapabilities; }
    public void setExtensionProvidesCapabilities(List<String> v) { this.extensionProvidesCapabilities = v; }

    public List<String> getExtensionRequiresCapabilities() { return extensionRequiresCapabilities; }
    public void setExtensionRequiresCapabilities(List<String> v) { this.extensionRequiresCapabilities = v; }

    public boolean isHasQuarkusBuildPlugin() { return hasQuarkusBuildPlugin; }
    public void setHasQuarkusBuildPlugin(boolean hasQuarkusBuildPlugin) { this.hasQuarkusBuildPlugin = hasQuarkusBuildPlugin; }

    public String getQuarkusBuildSkipWhen() { return quarkusBuildSkipWhen; }
    public void setQuarkusBuildSkipWhen(String quarkusBuildSkipWhen) { this.quarkusBuildSkipWhen = quarkusBuildSkipWhen; }

    public boolean isHasGenerateCodeGoal() { return hasGenerateCodeGoal; }
    public void setHasGenerateCodeGoal(boolean hasGenerateCodeGoal) { this.hasGenerateCodeGoal = hasGenerateCodeGoal; }

    public boolean isHasGenerateCodeTestsGoal() { return hasGenerateCodeTestsGoal; }
    public void setHasGenerateCodeTestsGoal(boolean v) { this.hasGenerateCodeTestsGoal = v; }

    public String getGenerateCodeSkipWhen() { return generateCodeSkipWhen; }
    public void setGenerateCodeSkipWhen(String generateCodeSkipWhen) { this.generateCodeSkipWhen = generateCodeSkipWhen; }

    public Map<String, String> getQuarkusBuildProperties() { return quarkusBuildProperties; }
    public void setQuarkusBuildProperties(Map<String, String> quarkusBuildProperties) { this.quarkusBuildProperties = quarkusBuildProperties; }

    public List<String> getDeploymentClasspath() { return deploymentClasspath; }
    public void setDeploymentClasspath(List<String> deploymentClasspath) { this.deploymentClasspath = deploymentClasspath; }

    public List<String> getRuntimeExtensionArtifacts() { return runtimeExtensionArtifacts; }
    public void setRuntimeExtensionArtifacts(List<String> runtimeExtensionArtifacts) { this.runtimeExtensionArtifacts = runtimeExtensionArtifacts; }

    public Map<String, String> getExtensionDevProperties() { return extensionDevProperties; }
    public void setExtensionDevProperties(Map<String, String> extensionDevProperties) { this.extensionDevProperties = extensionDevProperties; }

    public Set<String> getOptionalClasspathEntries() { return optionalClasspathEntries; }
    public void setOptionalClasspathEntries(Set<String> optionalClasspathEntries) { this.optionalClasspathEntries = optionalClasspathEntries; }

    public Set<String> getOptionalReactorDependencies() { return optionalReactorDependencies; }
    public void setOptionalReactorDependencies(Set<String> optionalReactorDependencies) { this.optionalReactorDependencies = optionalReactorDependencies; }
    public List<String> getTestReactorDependencies() { return testReactorDependencies; }
    public void setTestReactorDependencies(List<String> testReactorDependencies) { this.testReactorDependencies = testReactorDependencies; }
    public List<String> getBuildOrderReactorDependencies() { return buildOrderReactorDependencies; }
    public void setBuildOrderReactorDependencies(List<String> v) { this.buildOrderReactorDependencies = v; }
    public List<String> getTestJarReactorDependencies() { return testJarReactorDependencies; }
    public void setTestJarReactorDependencies(List<String> testJarReactorDependencies) { this.testJarReactorDependencies = testJarReactorDependencies; }

    public Map<String, Set<String>> getReactorDependencyExclusions() { return reactorDependencyExclusions; }
    public void setReactorDependencyExclusions(Map<String, Set<String>> v) { this.reactorDependencyExclusions = v; }
    /** Both are module keys (groupId:artifactId). */
    public void addReactorDependencyExclusion(String depKey, String excludedKey) {
        reactorDependencyExclusions.computeIfAbsent(depKey, k -> new LinkedHashSet<>()).add(excludedKey);
    }
    public Set<String> getReactorDependencyExclusionsFor(String depKey) {
        return reactorDependencyExclusions.getOrDefault(depKey, Set.of());
    }

    public boolean isApCacheable() { return apCacheable; }
    public void setApCacheable(boolean apCacheable) { this.apCacheable = apCacheable; }

    public boolean isHasCodeGenProviders() { return hasCodeGenProviders; }
    public void setHasCodeGenProviders(boolean hasCodeGenProviders) { this.hasCodeGenProviders = hasCodeGenProviders; }
    public boolean isHasSisuPlugin() { return hasSisuPlugin; }
    public void setHasSisuPlugin(boolean hasSisuPlugin) { this.hasSisuPlugin = hasSisuPlugin; }
    public List<CopyResources> getCopyResources() { return copyResources; }
    public void setCopyResources(List<CopyResources> copyResources) { this.copyResources = copyResources; }
    public boolean isHasTestJarGoal() { return hasTestJarGoal; }
    public void setHasTestJarGoal(boolean v) { this.hasTestJarGoal = v; }
    public List<ModuleServicesExecution> getModuleServices() { return moduleServices; }
    public void setModuleServices(List<ModuleServicesExecution> moduleServices) { this.moduleServices = moduleServices; }

    public String getProtocVersion() { return protocVersion; }
    public void setProtocVersion(String protocVersion) { this.protocVersion = protocVersion; }

    public String getGrpcVersion() { return grpcVersion; }
    public void setGrpcVersion(String grpcVersion) { this.grpcVersion = grpcVersion; }

    public String getQuarkusGrpcVersion() { return quarkusGrpcVersion; }
    public void setQuarkusGrpcVersion(String quarkusGrpcVersion) { this.quarkusGrpcVersion = quarkusGrpcVersion; }

    public String getFormatterPluginVersion() { return formatterPluginVersion; }
    public void setFormatterPluginVersion(String formatterPluginVersion) { this.formatterPluginVersion = formatterPluginVersion; }

    public boolean isHasImpsortPlugin() { return hasImpsortPlugin; }
    public void setHasImpsortPlugin(boolean hasImpsortPlugin) { this.hasImpsortPlugin = hasImpsortPlugin; }

    public boolean isHasSpotlessPlugin() { return hasSpotlessPlugin; }
    public void setHasSpotlessPlugin(boolean hasSpotlessPlugin) { this.hasSpotlessPlugin = hasSpotlessPlugin; }

    public boolean isHasEnforcerPlugin() { return hasEnforcerPlugin; }
    public void setHasEnforcerPlugin(boolean hasEnforcerPlugin) { this.hasEnforcerPlugin = hasEnforcerPlugin; }

    public String getSpotlessPluginVersion() { return spotlessPluginVersion; }
    public void setSpotlessPluginVersion(String spotlessPluginVersion) { this.spotlessPluginVersion = spotlessPluginVersion; }

    public Map<String, String> getAllReactorExtensionDeployments() { return allReactorExtensionDeployments; }
    public void setAllReactorExtensionDeployments(Map<String, String> m) { this.allReactorExtensionDeployments = m; }

    public List<String> getKotlinCompilerPlugins() { return kotlinCompilerPlugins; }
    public String getProtobufProtocVersion() { return protobufProtocVersion; }
    public void setProtobufProtocVersion(String v) { this.protobufProtocVersion = v; }
    public String getProtobufGrpcPluginVersion() { return protobufGrpcPluginVersion; }
    public void setProtobufGrpcPluginVersion(String v) { this.protobufGrpcPluginVersion = v; }
    public String getKotlinVersion() { return kotlinVersion; }
    public void setKotlinVersion(String v) { this.kotlinVersion = v; }
    public String getKotlinLanguageVersion() { return kotlinLanguageVersion; }
    public void setKotlinLanguageVersion(String v) { this.kotlinLanguageVersion = v; }
    public String getKotlinApiVersion() { return kotlinApiVersion; }
    public void setKotlinApiVersion(String v) { this.kotlinApiVersion = v; }
    public void setKotlinCompilerPlugins(List<String> v) { this.kotlinCompilerPlugins = v; }

    public List<String> getKotlinPluginOptions() { return kotlinPluginOptions; }
    public void setKotlinPluginOptions(List<String> v) { this.kotlinPluginOptions = v; }

    public String getParentGroupId() { return parentGroupId; }
    public void setParentGroupId(String parentGroupId) { this.parentGroupId = parentGroupId; this.parentKey = null; }

    public String getParentArtifactId() { return parentArtifactId; }
    public void setParentArtifactId(String parentArtifactId) { this.parentArtifactId = parentArtifactId; this.parentKey = null; }

    public String getProjectName() { return projectName; }
    public void setProjectName(String projectName) { this.projectName = projectName; }

    public String getProjectMavenPrerequisite() { return projectMavenPrerequisite; }
    public void setProjectMavenPrerequisite(String projectMavenPrerequisite) { this.projectMavenPrerequisite = projectMavenPrerequisite; }

    public String getProjectDescription() { return projectDescription; }
    public void setProjectDescription(String projectDescription) { this.projectDescription = projectDescription; }

    public List<ShadeExecution> getShadeExecutions() { return shadeExecutions; }
    public void setShadeExecutions(List<ShadeExecution> shadeExecutions) { this.shadeExecutions = shadeExecutions; }
    public List<JarExecution> getJarExecutions() { return jarExecutions; }
    public void setJarExecutions(List<JarExecution> jarExecutions) { this.jarExecutions = jarExecutions; }

    @Override
    public String toString() {
        return groupId + ":" + artifactId + ":" + version + " [" + packaging + "]";
    }
}
