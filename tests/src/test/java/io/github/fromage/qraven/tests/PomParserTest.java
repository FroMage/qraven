package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.PomParser;

import org.apache.maven.model.Dependency;
import org.apache.maven.model.Model;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PomParserTest {

    static final Path TEST_PROJECTS = Path.of(System.getProperty("user.dir"))
            .getParent().resolve("test-projects");

    static List<ModuleInfo> parseProject(String projectName) {
        Path projectDir = TEST_PROJECTS.resolve(projectName);
        DependencyResolver resolver = new DependencyResolver();
        PomParser parser = new PomParser(projectDir, resolver);
        return parser.parseProject();
    }

    static ModuleInfo findModule(List<ModuleInfo> modules, String artifactId) {
        return modules.stream()
                .filter(m -> artifactId.equals(m.getArtifactId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Module not found: " + artifactId));
    }

    @Nested
    class OutputDirectory {

        @Test
        void generateLogGoesToOutputDirectory(@TempDir Path out) {
            Path projectDir = TEST_PROJECTS.resolve("simple-jar");
            new PomParser(projectDir, out, new DependencyResolver()).parseProject();
            assertThat(out.resolve("generate.log")).exists();
        }
    }

    @Nested
    class SimpleJar {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("simple-jar");
        }

        @Test
        void parsesSingleModule() {
            assertThat(modules).hasSize(1);
        }

        @Test
        void parsesGAV() {
            ModuleInfo info = modules.get(0);
            assertThat(info.getGroupId()).isEqualTo("com.test");
            assertThat(info.getArtifactId()).isEqualTo("simple-jar");
            assertThat(info.getVersion()).isEqualTo("1.0.0");
        }

        @Test
        void parsesPackaging() {
            assertThat(modules.get(0).getPackaging()).isEqualTo("jar");
        }

        @Test
        void parsesProjectName() {
            assertThat(modules.get(0).getProjectName()).isEqualTo("Simple JAR Project");
        }

        @Test
        void detectsJavaSources() {
            ModuleInfo info = modules.get(0);
            assertThat(info.isHasJavaSources()).isTrue();
            assertThat(info.isHasKotlinSources()).isFalse();
            assertThat(info.isHasTestJavaSources()).isFalse();
            assertThat(info.isHasTestKotlinSources()).isFalse();
        }

        @Test
        void detectsResourceDir() {
            List<ModuleInfo.ResourceDir> resourceDirs = modules.get(0).getResourceDirs();
            assertThat(resourceDirs).hasSize(1);
            assertThat(resourceDirs.get(0).directory()).isEqualTo("src/main/resources");
            assertThat(resourceDirs.get(0).filtering()).isFalse();
        }

        @Test
        void extractsCompilerRelease() {
            List<String> args = modules.get(0).getCompilerArgs();
            assertThat(args).contains("--release", "17");
        }

        @Test
        void hasNoReactorDependencies() {
            assertThat(modules.get(0).getReactorDependencies()).isEmpty();
        }

        @Test
        void hasNoExternalClasspath() {
            assertThat(modules.get(0).getCompileClasspath()).isEmpty();
        }

        @Test
        void noJandex() {
            assertThat(modules.get(0).isNeedsJandexIndex()).isFalse();
        }

        @Test
        void noShade() {
            assertThat(modules.get(0).getShadeExecutions()).isEmpty();
        }

        @Test
        void onlyDefaultManifestEntries() {
            // Nothing configured: only what maven-archiver always adds.
            assertThat(modules.get(0).getManifestEntries()).containsOnlyKeys("Build-Jdk-Spec");
        }

        @Test
        void noQuarkusPlugins() {
            ModuleInfo info = modules.get(0);
            assertThat(info.isHasExtensionPlugin()).isFalse();
            assertThat(info.isHasQuarkusBuildPlugin()).isFalse();
        }
    }

    @Nested
    class MultiModule {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("multi-module");
        }

        @Test
        void parsesAllModules() {
            assertThat(modules).hasSize(4);
        }

        @Test
        void childrenAreBuiltAfterTheirReactorParent() {
            for (String childId : List.of("core", "util", "app")) {
                assertThat(findModule(modules, childId).getBuildOrderReactorDependencies())
                        .as("build order of %s", childId).contains("com.test:multi-module-parent");
            }
            assertThat(findModule(modules, "multi-module-parent").getBuildOrderReactorDependencies())
                    .isEmpty();
        }

        @Test
        void parentIsPomPackaging() {
            ModuleInfo parent = findModule(modules, "multi-module-parent");
            assertThat(parent.getPackaging()).isEqualTo("pom");
        }

        @Test
        void childrenInheritGroupId() {
            for (String childId : List.of("core", "util", "app")) {
                ModuleInfo child = findModule(modules, childId);
                assertThat(child.getGroupId()).isEqualTo("com.test");
            }
        }

        @Test
        void childrenInheritVersion() {
            for (String childId : List.of("core", "util", "app")) {
                ModuleInfo child = findModule(modules, childId);
                assertThat(child.getVersion()).isEqualTo("1.0.0");
            }
        }

        @Test
        void childrenHaveParentRef() {
            ModuleInfo core = findModule(modules, "core");
            assertThat(core.getParentGroupId()).isEqualTo("com.test");
            assertThat(core.getParentArtifactId()).isEqualTo("multi-module-parent");
        }

        @Test
        void coreHasNoReactorDeps() {
            ModuleInfo core = findModule(modules, "core");
            assertThat(core.getReactorDependencies()).isEmpty();
        }

        @Test
        void utilDependsOnCore() {
            ModuleInfo util = findModule(modules, "util");
            assertThat(util.getReactorDependencies()).containsExactly("com.test:core");
        }

        @Test
        void appDependsOnUtil() {
            ModuleInfo app = findModule(modules, "app");
            assertThat(app.getReactorDependencies()).contains("com.test:util");
        }

        @Test
        void appHasExternalDependency() {
            ModuleInfo app = findModule(modules, "app");
            assertThat(app.getCompileClasspath()).isNotEmpty();
            assertThat(app.getCompileClasspath()).anyMatch(p -> p.contains("commons-lang3"));
        }

        @Test
        void allChildrenHaveJavaSources() {
            for (String childId : List.of("core", "util", "app")) {
                ModuleInfo child = findModule(modules, childId);
                assertThat(child.isHasJavaSources())
                        .as("Module %s should have Java sources", childId)
                        .isTrue();
            }
        }

        @Test
        void allChildrenInheritCompilerRelease() {
            for (String childId : List.of("core", "util", "app")) {
                ModuleInfo child = findModule(modules, childId);
                assertThat(child.getCompilerArgs())
                        .as("Module %s should have --release 17", childId)
                        .contains("--release", "17");
            }
        }

        @Test
        void parentHasNoJavaSources() {
            ModuleInfo parent = findModule(modules, "multi-module-parent");
            assertThat(parent.isHasJavaSources()).isFalse();
        }
    }

    @Nested
    class ResourcesAndFiltering {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("resources-and-filtering");
        }

        @Test
        void parsesGAV() {
            ModuleInfo info = modules.get(0);
            assertThat(info.getGroupId()).isEqualTo("com.test");
            assertThat(info.getArtifactId()).isEqualTo("resources-and-filtering");
            assertThat(info.getVersion()).isEqualTo("2.0.0");
        }

        @Test
        void detectsTwoResourceDirs() {
            List<ModuleInfo.ResourceDir> dirs = modules.get(0).getResourceDirs();
            assertThat(dirs).hasSize(2);
        }

        @Test
        void firstResourceDirNotFiltered() {
            ModuleInfo.ResourceDir dir = modules.get(0).getResourceDirs().get(0);
            assertThat(dir.directory()).isEqualTo("src/main/resources");
            assertThat(dir.filtering()).isFalse();
        }

        @Test
        void secondResourceDirFiltered() {
            ModuleInfo.ResourceDir dir = modules.get(0).getResourceDirs().get(1);
            assertThat(dir.directory()).isEqualTo("src/main/resources-filtered");
            assertThat(dir.filtering()).isTrue();
        }

        @Test
        void filterPropertiesContainProjectCoordinates() {
            Map<String, String> props = modules.get(0).getFilterProperties();
            assertThat(props).containsEntry("project.groupId", "com.test");
            assertThat(props).containsEntry("project.artifactId", "resources-and-filtering");
            assertThat(props).containsEntry("project.version", "2.0.0");
        }

        @Test
        void filterPropertiesContainCustomProperties() {
            Map<String, String> props = modules.get(0).getFilterProperties();
            assertThat(props).containsEntry("app.name", "TestApp");
            assertThat(props).containsEntry("app.version", "2.0");
        }
    }

    @Nested
    class JandexProject {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("jandex-project");
        }

        @Test
        void detectsJandexPlugin() {
            assertThat(modules.get(0).isNeedsJandexIndex()).isTrue();
        }

        @Test
        void hasJavaSources() {
            assertThat(modules.get(0).isHasJavaSources()).isTrue();
        }
    }

    @Nested
    class ManifestEntries {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("manifest-entries");
        }

        @Test
        void extractsManifestEntries() {
            Map<String, String> entries = modules.get(0).getManifestEntries();
            assertThat(entries).containsEntry("Implementation-Title", "TestProject");
            assertThat(entries).containsEntry("Custom-Header", "hello");
        }

        @Test
        void manifestVersionIsInterpolated() {
            Map<String, String> entries = modules.get(0).getManifestEntries();
            assertThat(entries).containsEntry("Implementation-Version", "1.0.0");
        }
    }

    @Nested
    class ManagedManifestEntries {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("manifest-managed");
        }

        @Test
        void readsJarPluginConfiguredOnlyInPluginManagement() {
            Map<String, String> entries = modules.get(0).getManifestEntries();
            assertThat(entries).containsEntry("Implementation-URL", "https://example.com/managed");
        }

        @Test
        void addsMavenArchiverDefaults() {
            Map<String, String> entries = modules.get(0).getManifestEntries();
            assertThat(entries).containsEntry("Created-By", "Maven JAR Plugin 3.4.2");
            assertThat(entries).containsEntry("Build-Jdk-Spec", System.getProperty("java.specification.version"));
        }

        @Test
        void javaVersionOnlyForJarPlugin35AndLater() {
            // The project pins maven-jar-plugin 3.4.2, whose archiver doesn't write Java-Version.
            assertThat(modules.get(0).getManifestEntries()).doesNotContainKey("Java-Version");
        }

        @Test
        void addsDefaultSpecificationAndImplementationEntries() {
            Map<String, String> entries = modules.get(0).getManifestEntries();
            assertThat(entries).containsEntry("Specification-Title", "Manifest Managed Project");
            assertThat(entries).containsEntry("Specification-Version", "2.3");
            assertThat(entries).containsEntry("Implementation-Title", "Manifest Managed Project");
            assertThat(entries).containsEntry("Implementation-Version", "2.3.4-SNAPSHOT");
        }

        @Test
        void configuredEntriesAreSortedAfterTheDefaults() {
            List<String> keys = new java.util.ArrayList<>(modules.get(0).getManifestEntries().keySet());
            assertThat(keys.subList(keys.size() - 3, keys.size()))
                    .containsExactly("A-First", "Implementation-URL", "Z-Last");
            assertThat(keys.indexOf("Implementation-Version")).isLessThan(keys.indexOf("A-First"));
        }

        @Test
        void dropsUnresolvedPlaceholders() {
            assertThat(modules.get(0).getManifestEntries()).doesNotContainKey("Computed");
        }
    }

    @Nested
    class CompilerConfig {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("compiler-config");
        }

        @Test
        void extractsRelease() {
            List<String> args = modules.get(0).getCompilerArgs();
            assertThat(args).contains("--release", "17");
        }

        @Test
        void extractsParameters() {
            List<String> args = modules.get(0).getCompilerArgs();
            assertThat(args).contains("-parameters");
        }

        @Test
        void extractsExtraCompilerArg() {
            List<String> args = modules.get(0).getCompilerArgs();
            assertThat(args).contains("-Xlint:unchecked");
        }
    }

    @Nested
    class UnresolvedProcessorVersion {

        @Test
        void usesTheManagedVersionWhenTheProcessorsVersionIsAnUndefinedProperty() {
            ModuleInfo app = findModule(parseProject("ap-unresolved-version"), "ap-app");

            assertThat(app.getAnnotationProcessorPaths())
                    .hasSize(1)
                    .allSatisfy(p -> assertThat(p).contains("test-processor/1.0.0/").doesNotContain("${"));
        }
    }

    @Nested
    class EmptyReleaseOverride {

        static ModuleInfo module;

        @BeforeAll
        static void parse() {
            module = parseProject("release-override").get(0);
        }

        @Test
        void doesNotPassReleaseWhenTheExecutionEmptiesIt() {
            assertThat(module.getCompilerArgs()).doesNotContain("--release");
        }

        @Test
        void usesSourceAndTargetInstead() {
            assertThat(module.getCompilerArgs()).containsSubsequence("-source", "17").containsSubsequence("-target", "17");
        }

        @Test
        void keepsTheAddExports() {
            assertThat(module.getCompilerArgs()).contains("--add-exports=java.base/jdk.internal.module=ALL-UNNAMED");
        }

        @Test
        void theTestCompilationKeepsReleaseAndLeavesTheMainExecutionsArgumentsOut() {
            assertThat(module.getTestCompilerArgs()).containsSubsequence("--release", "17")
                    .doesNotContain("--add-exports=java.base/jdk.internal.module=ALL-UNNAMED", "-source", "-target");
        }
    }

    @Nested
    class CodeStylePlugins {

        @Test
        void detectsTheCodeStylePluginsTheProjectDeclares() {
            ModuleInfo m = parseProject("formatting-project").get(0);
            assertThat(m.isHasImpsortPlugin()).isTrue();
            assertThat(m.isHasSpotlessPlugin()).isTrue();
            assertThat(m.isHasEnforcerPlugin()).isTrue();
        }

        @Test
        void doesNotEnableThemForAProjectThatDeclaresNone() {
            ModuleInfo m = parseProject("simple-jar").get(0);
            assertThat(m.isHasImpsortPlugin()).isFalse();
            assertThat(m.isHasSpotlessPlugin()).isFalse();
            assertThat(m.isHasEnforcerPlugin()).isFalse();
        }
    }

    @Nested
    class ResourcePatterns {

        @Test
        void keepsTheFilteringIncludesAndExcludesOfEachResource() {
            List<ModuleInfo.ResourceDir> dirs = parseProject("resource-patterns").get(0).getResourceDirs();

            assertThat(dirs).hasSize(2);
            assertThat(dirs.get(0).filtering()).isFalse();
            assertThat(dirs.get(0).includes()).isEmpty();
            assertThat(dirs.get(1).filtering()).isTrue();
            assertThat(dirs.get(1).includes()).containsExactly("**/*.properties");
            assertThat(dirs.get(1).excludes()).containsExactly("**/skipped.properties");
        }
    }

    @Nested
    class ShadeProject {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("shade-project");
        }

        @Test
        void detectsShadePlugin() {
            assertThat(modules.get(0).getShadeExecutions()).isNotEmpty();
        }

        @Test
        void shadeExecutionHasCorrectId() {
            ModuleInfo.ShadeExecution exec = modules.get(0).getShadeExecutions().get(0);
            assertThat(exec.id()).isEqualTo("shade-commons");
        }

        @Test
        void shadeIsAttached() {
            ModuleInfo.ShadeExecution exec = modules.get(0).getShadeExecutions().get(0);
            assertThat(exec.attached()).isTrue();
        }

        @Test
        void shadeHasClassifier() {
            ModuleInfo.ShadeExecution exec = modules.get(0).getShadeExecutions().get(0);
            assertThat(exec.classifier()).isEqualTo("shaded");
        }

        @Test
        void shadeIncludesCommonsLang3() {
            ModuleInfo.ShadeExecution exec = modules.get(0).getShadeExecutions().get(0);
            assertThat(exec.includeArtifacts()).contains("org.apache.commons:commons-lang3");
        }

        @Test
        void shadeHasFilters() {
            ModuleInfo.ShadeExecution exec = modules.get(0).getShadeExecutions().get(0);
            assertThat(exec.filters()).isNotEmpty();
            ModuleInfo.ShadeFilter filter = exec.filters().get(0);
            assertThat(filter.artifact()).isEqualTo("*:*");
            assertThat(filter.excludes()).contains("META-INF/MANIFEST.MF", "META-INF/*.SF");
        }

        @Test
        void shadeHasMainClass() {
            ModuleInfo.ShadeExecution exec = modules.get(0).getShadeExecutions().get(0);
            assertThat(exec.mainClass()).isEqualTo("com.test.ShadeMain");
        }
    }

    @Nested
    class TestCompilation {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("test-compilation");
        }

        @Test
        void parsesAllModules() {
            assertThat(modules).hasSize(4);
        }

        @Test
        void libHasTestSources() {
            ModuleInfo lib = findModule(modules, "lib");
            assertThat(lib.isHasTestJavaSources()).isTrue();
        }

        @Test
        void appHasTestSources() {
            ModuleInfo app = findModule(modules, "app");
            assertThat(app.isHasTestJavaSources()).isTrue();
        }

        @Test
        void appDependsOnLib() {
            ModuleInfo app = findModule(modules, "app");
            assertThat(app.getReactorDependencies()).contains("com.test:lib");
        }

        @Test
        void appHasTestReactorDep() {
            ModuleInfo app = findModule(modules, "app");
            assertThat(app.getTestReactorDependencies()).contains("com.test:lib-testutils");
        }

        @Test
        void libTestutilsDependsOnLib() {
            ModuleInfo utils = findModule(modules, "lib-testutils");
            assertThat(utils.getReactorDependencies()).contains("com.test:lib");
        }
    }

    @Nested
    class PluginDependency {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("plugin-dependency");
        }

        @Test
        void reactorModuleUsedByAPluginIsBuiltBeforeTheModuleUsingIt() {
            ModuleInfo app = findModule(modules, "plugin-dependency-app");
            assertThat(app.getBuildOrderReactorDependencies()).contains("com.test:plugin-dependency-rules");
            assertThat(app.getReactorDependencies()).doesNotContain("com.test:plugin-dependency-rules");
        }

        @Test
        void aModuleIsNotBuiltAfterItself() {
            assertThat(findModule(modules, "plugin-dependency-rules").getBuildOrderReactorDependencies())
                    .doesNotContain("com.test:plugin-dependency-rules");
        }
    }

    @Nested
    class PomTypeDependency {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("pom-type-dependency");
        }

        @Test
        void isOnlyBuiltBefore() {
            ModuleInfo app = findModule(modules, "app");
            // lib (the pom-type dependency), and the reactor parent: both only order the build.
            assertThat(app.getBuildOrderReactorDependencies())
                    .containsExactlyInAnyOrder("com.test:lib", "com.test:pom-type-dependency-parent");
        }

        @Test
        void isNotOnTheTestClasspath() {
            ModuleInfo app = findModule(modules, "app");
            assertThat(app.getTestReactorDependencies()).isEmpty();
            assertThat(app.getReactorDependencies()).isEmpty();
        }
    }

    @Nested
    class TestJarDependency {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("test-jar-dependency");
        }

        @Test
        void parsesAllModules() {
            assertThat(modules).hasSize(3);
        }

        @Test
        void consumerDependsOnBase() {
            ModuleInfo consumer = findModule(modules, "consumer");
            assertThat(consumer.getReactorDependencies()).contains("com.test:base");
        }

        @Test
        void consumerHasTestJarDep() {
            ModuleInfo consumer = findModule(modules, "consumer");
            assertThat(consumer.getTestJarReactorDependencies()).contains("com.test:base");
        }

        @Test
        void baseHasTestSources() {
            ModuleInfo base = findModule(modules, "base");
            assertThat(base.isHasTestJavaSources()).isTrue();
        }
    }

    @Nested
    class PerCompilationProcessors {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("per-compilation-processors");
        }

        @Test
        void processorOfTheCompileExecutionIsNotUsedForTests() {
            ModuleInfo m = findModule(modules, "main-only");
            assertThat(m.getAnnotationProcessorPaths()).anyMatch(p -> p.contains("test-processor"));
            assertThat(m.getTestAnnotationProcessorPaths()).isEmpty();
            assertThat(m.isTestApCacheable()).isFalse();
        }

        @Test
        void processorOfTheTestCompileExecutionIsNotUsedForMain() {
            ModuleInfo m = findModule(modules, "test-only");
            assertThat(m.getAnnotationProcessorPaths()).isEmpty();
            assertThat(m.getTestAnnotationProcessorPaths()).anyMatch(p -> p.contains("test-processor"));
        }
    }

    /**
     * The reactor annotation processor expansion was a nested scan over all modules; it now uses a
     * map from expected artifact path to module. The result must be identical to the former scan.
     */
    @Nested
    class ReactorProcessorExpansionEquivalence {

        /** The former algorithm, verbatim apart from taking the module list explicitly. */
        static List<String> legacyExpand(List<String> declared, List<ModuleInfo> modules,
                                         DependencyResolver resolver) {
            Map<String, ModuleInfo> byKey = new java.util.LinkedHashMap<>();
            for (ModuleInfo m : modules) {
                byKey.put(m.getKey(), m);
            }
            List<String> expanded = new java.util.ArrayList<>();
            for (String path : declared) {
                expanded.add(path);
                for (ModuleInfo m : modules) {
                    String expectedPath = resolver.expectedArtifactPath(m.getGroupId(), m.getArtifactId(), m.getVersion());
                    if (expectedPath.equals(path)) {
                        for (String cp : m.getCompileClasspath()) {
                            if (!expanded.contains(cp) && !declared.contains(cp)) {
                                expanded.add(cp);
                            }
                        }
                        for (String depId : m.getReactorDependencies()) {
                            ModuleInfo dep = byKey.get(depId);
                            if (dep != null) {
                                String depPath = resolver.expectedArtifactPath(dep.getGroupId(), dep.getArtifactId(), dep.getVersion());
                                if (!expanded.contains(depPath) && !declared.contains(depPath)) {
                                    expanded.add(depPath);
                                }
                            }
                        }
                        break;
                    }
                }
            }
            return expanded.size() > declared.size() ? expanded : declared;
        }

        @Test
        void sameResultAsLinearScan() {
            int withProcessors = 0;
            for (String project : List.of("with-annotation-processor", "per-compilation-processors", "multi-module")) {
                DependencyResolver resolver = new DependencyResolver();
                List<ModuleInfo> modules = new PomParser(TEST_PROJECTS.resolve(project), resolver).parseProject();
                for (ModuleInfo m : modules) {
                    if (!m.getDeclaredAnnotationProcessorPaths().isEmpty()) {
                        withProcessors++;
                        assertThat(m.getAnnotationProcessorPaths()).as(project + ":" + m.getArtifactId())
                                .isEqualTo(legacyExpand(m.getDeclaredAnnotationProcessorPaths(), modules, resolver));
                    }
                    if (!m.getDeclaredTestAnnotationProcessorPaths().isEmpty()) {
                        assertThat(m.getTestAnnotationProcessorPaths()).as(project + ":" + m.getArtifactId())
                                .isEqualTo(legacyExpand(m.getDeclaredTestAnnotationProcessorPaths(), modules, resolver));
                    }
                }
            }
            assertThat(withProcessors).isPositive();
        }
    }

    @Nested
    class TestOnlyClassifierDependency {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("test-classifier-dependency");
        }

        @Test
        void testDependencyDifferingOnlyByClassifierIsResolved() {
            ModuleInfo m = findModule(modules, "test-classifier-dependency");
            assertThat(m.getTestCompileClasspath()).anyMatch(p -> p.endsWith("commons-lang3-3.17.0-tests.jar"));
        }
    }

    @Nested
    class AnnotationProcessor {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("with-annotation-processor");
        }

        @Test
        void parsesAllModules() {
            assertThat(modules).hasSize(3);
        }

        @Test
        void appHasAnnotationProcessorPaths() {
            ModuleInfo app = findModule(modules, "ap-app");
            assertThat(app.getAnnotationProcessorPaths()).isNotEmpty();
        }

        @Test
        void appApPathContainsProcessor() {
            ModuleInfo app = findModule(modules, "ap-app");
            assertThat(app.getAnnotationProcessorPaths())
                    .anyMatch(p -> p.contains("test-processor"));
        }

        @Test
        void pluginLevelProcessorAppliesToTestsToo() {
            ModuleInfo app = findModule(modules, "ap-app");
            assertThat(app.getTestAnnotationProcessorPaths())
                    .anyMatch(p -> p.contains("test-processor"));
        }

        @Test
        void appHasParametersFlag() {
            ModuleInfo app = findModule(modules, "ap-app");
            assertThat(app.getCompilerArgs()).contains("-parameters");
        }

        @Test
        void processorHasNoApPaths() {
            ModuleInfo processor = findModule(modules, "test-processor");
            assertThat(processor.getAnnotationProcessorPaths()).isEmpty();
        }

        @Test
        void appDependsOnProcessor() {
            ModuleInfo app = findModule(modules, "ap-app");
            assertThat(app.getReactorDependencies()).contains("com.test:test-processor");
        }
    }

    @Nested
    class FakeQuarkusExtension {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("fake-quarkus-extension");
        }

        @Test
        void parsesAllModules() {
            assertThat(modules).hasSize(3);
        }

        @Test
        void runtimeDetectsExtensionPlugin() {
            ModuleInfo runtime = findModule(modules, "fake-extension");
            assertThat(runtime.isHasExtensionPlugin()).isTrue();
        }

        @Test
        void runtimeHasDeploymentArtifact() {
            ModuleInfo runtime = findModule(modules, "fake-extension");
            String deploymentArtifact = runtime.getExtensionDescriptorProperties()
                    .get("deployment-artifact");
            assertThat(deploymentArtifact)
                    .isEqualTo("com.test.ext:fake-extension-deployment:1.0.0");
        }

        @Test
        void runtimeHasParentFirstArtifacts() {
            ModuleInfo runtime = findModule(modules, "fake-extension");
            assertThat(runtime.getExtensionParentFirstArtifacts())
                    .contains("com.test.ext:fake-extension");
        }

        @Test
        void runtimeHasExcludedArtifactsFromASecondExecution() {
            ModuleInfo runtime = findModule(modules, "fake-extension");
            assertThat(runtime.getExtensionExcludedArtifacts()).containsExactly("com.test.ext:fake-excluded");
        }

        @Test
        void runtimeHasProvidesCapability() {
            ModuleInfo runtime = findModule(modules, "fake-extension");
            assertThat(runtime.getExtensionProvidesCapabilities())
                    .contains("com.test.ext.fake");
        }

        @Test
        void runtimeHasConditionalDependenciesFromTheExecution() {
            ModuleInfo runtime = findModule(modules, "fake-extension");
            assertThat(runtime.getExtensionConditionalDependencies())
                    .containsExactly("com.test.ext:fake-extra:1.0.0");
        }

        @Test
        void runtimeHasDependencyConditionFromASecondExecution() {
            ModuleInfo runtime = findModule(modules, "fake-extension");
            assertThat(runtime.getExtensionDependencyCondition())
                    .containsExactly("com.test.ext:fake-trigger", "com.test.ext:fake-other-trigger");
        }

        @Test
        void runtimeHasConditionalDevDependenciesFromThePlugin() {
            ModuleInfo runtime = findModule(modules, "fake-extension");
            assertThat(runtime.getExtensionConditionalDevDependencies())
                    .containsExactly("com.test.ext:fake-dev-extra:1.0.0");
        }

        @Test
        void deploymentNotAnExtension() {
            ModuleInfo deployment = findModule(modules, "fake-extension-deployment");
            assertThat(deployment.isHasExtensionPlugin()).isFalse();
        }

        @Test
        void deploymentDependsOnRuntime() {
            ModuleInfo deployment = findModule(modules, "fake-extension-deployment");
            assertThat(deployment.getReactorDependencies()).contains("com.test.ext:fake-extension");
        }

        @Test
        void noQuarkusBuildPlugin() {
            ModuleInfo runtime = findModule(modules, "fake-extension");
            assertThat(runtime.isHasQuarkusBuildPlugin()).isFalse();
        }
    }

    @Nested
    class KotlinProject {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("kotlin-project");
        }

        @Test
        void parsesAllModules() {
            assertThat(modules).hasSize(3);
        }

        @Test
        void recordsTheKotlinVersionTheProjectBuildsWith() {
            assertThat(findModule(modules, "kotlin-lib").getKotlinVersion()).isEqualTo("1.9.22");
        }

        @Test
        void libHasKotlinSources() {
            ModuleInfo lib = findModule(modules, "kotlin-lib");
            assertThat(lib.isHasKotlinSources()).isTrue();
        }

        @Test
        void libHasNoJavaSources() {
            ModuleInfo lib = findModule(modules, "kotlin-lib");
            assertThat(lib.isHasJavaSources()).isFalse();
        }

        @Test
        void libHasTestKotlinSources() {
            ModuleInfo lib = findModule(modules, "kotlin-lib");
            assertThat(lib.isHasTestKotlinSources()).isTrue();
        }

        @Test
        void mixedHasKotlinSources() {
            ModuleInfo mixed = findModule(modules, "kotlin-mixed");
            assertThat(mixed.isHasKotlinSources()).isTrue();
        }

        @Test
        void mixedHasJavaSources() {
            ModuleInfo mixed = findModule(modules, "kotlin-mixed");
            assertThat(mixed.isHasJavaSources()).isTrue();
        }

        @Test
        void mixedHasTestJavaSources() {
            ModuleInfo mixed = findModule(modules, "kotlin-mixed");
            assertThat(mixed.isHasTestJavaSources()).isTrue();
        }

        @Test
        void mixedDependsOnLib() {
            ModuleInfo mixed = findModule(modules, "kotlin-mixed");
            assertThat(mixed.getReactorDependencies()).contains("com.test:kotlin-lib");
        }

        @Test
        void libHasKotlinPluginOptions() {
            ModuleInfo lib = findModule(modules, "kotlin-lib");
            assertThat(lib.getKotlinPluginOptions()).isNotEmpty();
            assertThat(lib.getKotlinPluginOptions())
                    .anyMatch(o -> o.contains("com.test.MyOpen"));
        }

        @Test
        void parentHasNoKotlinSources() {
            ModuleInfo parent = findModule(modules, "kotlin-project-parent");
            assertThat(parent.isHasKotlinSources()).isFalse();
        }
    }

    @Nested
    class ProtobufProject {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("protobuf-project");
        }

        @Test
        void parsesSingleModule() {
            assertThat(modules).hasSize(1);
        }

        @Test
        void detectsProtobufSources() {
            assertThat(modules.get(0).isHasProtobufSources()).isTrue();
        }

        @Test
        void detectsTestProtobufSources() {
            assertThat(modules.get(0).isHasTestProtobufSources()).isTrue();
        }

        @Test
        void detectsGrpc() {
            assertThat(modules.get(0).isProtobufUsesGrpc()).isTrue();
        }

        @Test
        void recordsTheProtocVersionTheModulesPluginIsConfiguredWith() {
            // from the protocArtifact, whose classifier is an expression that isn't resolved
            assertThat(modules.get(0).getProtobufProtocVersion()).isEqualTo("3.25.1");
        }

        @Test
        void recordsTheGrpcPluginVersionTheModulesPluginIsConfiguredWith() {
            assertThat(modules.get(0).getProtobufGrpcPluginVersion()).isEqualTo("1.60.1");
        }

        @Test
        void detectsMutiny() {
            assertThat(modules.get(0).isProtobufUsesMutiny()).isTrue();
        }

        @Test
        void hasJavaSources() {
            assertThat(modules.get(0).isHasJavaSources()).isTrue();
        }
    }

    @Nested
    class AntlrProject {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("antlr-project");
        }

        @Test
        void parsesSingleModule() {
            assertThat(modules).hasSize(1);
        }

        @Test
        void detectsAntlrSources() {
            assertThat(modules.get(0).isHasAntlrSources()).isTrue();
        }

        @Test
        void detectsVisitorFlag() {
            assertThat(modules.get(0).isAntlrVisitor()).isTrue();
        }

        @Test
        void hasJavaSources() {
            assertThat(modules.get(0).isHasJavaSources()).isTrue();
        }
    }

    @Nested
    class OptionalDeps {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("optional-deps");
        }

        @Test
        void parsesAllModules() {
            assertThat(modules).hasSize(4);
        }

        @Test
        void libHasOptionalLibAsReactorDep() {
            ModuleInfo lib = findModule(modules, "lib");
            assertThat(lib.getReactorDependencies()).contains("com.test:optional-lib");
        }

        @Test
        void libMarksOptionalLibAsOptional() {
            ModuleInfo lib = findModule(modules, "lib");
            assertThat(lib.getOptionalReactorDependencies()).contains("com.test:optional-lib");
        }

        @Test
        void appDoesNotHaveOptionalLibAsReactorDep() {
            ModuleInfo app = findModule(modules, "app");
            assertThat(app.getReactorDependencies()).contains("com.test:lib");
            assertThat(app.getReactorDependencies()).doesNotContain("com.test:optional-lib");
        }

        @Test
        void appDoesNotHaveCommonsTextOnClasspath() {
            ModuleInfo app = findModule(modules, "app");
            for (String cp : app.getCompileClasspath()) {
                assertThat(cp).as("app compile classpath should not contain commons-text")
                        .doesNotContain("commons-text");
            }
        }
    }

    @Nested
    class PlatformBomProject {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("platform-bom");
        }

        @Test
        void detectsPlatformPropertiesGoal() {
            assertThat(findModule(modules, "test-platform-properties").getPlatformPropertiesFileName())
                    .isEqualTo("platform-properties.properties");
            assertThat(findModule(modules, "test-bom").getPlatformPropertiesFileName()).isNull();
        }

        @Test
        void flattensBomWithExcludesAndSorting() {
            Model flat = findModule(modules, "test-bom").getFlattenedBomModel();
            assertThat(flat).isNotNull();

            List<Dependency> deps = flat.getDependencyManagement().getDependencies();
            // properties artifact first, then alphabetical; junit (excludeArtifactKeys, child elements)
            // and only-test (excludeScopes, plain comma-separated value) are gone
            assertThat(deps).extracting(Dependency::getArtifactId)
                    .containsExactly("test-platform-properties", "alpha", "zed");
            assertThat(deps.get(0).getType()).isEqualTo("properties");
            assertThat(deps.get(0).getVersion()).isEqualTo("1.0.0");
            assertThat(deps.get(1).getExclusions()).extracting(e -> e.getArtifactId()).containsExactly("noise");
            assertThat(deps.get(2).getVersion()).as("interpolated").isEqualTo("2.0");
        }

        @Test
        void flattenedBomKeepsMetadataButNotParentOrProperties() {
            Model flat = findModule(modules, "test-bom").getFlattenedBomModel();
            assertThat(flat.getGroupId()).isEqualTo("com.test");
            assertThat(flat.getArtifactId()).isEqualTo("test-bom");
            assertThat(flat.getVersion()).isEqualTo("1.0.0");
            assertThat(flat.getPackaging()).isEqualTo("pom");
            assertThat(flat.getDescription()).isEqualTo("A BOM to flatten");
            assertThat(flat.getParent()).isNull();
            assertThat(flat.getProperties()).isEmpty();
        }

        @Test
        void otherModulesAreNotFlattened() {
            assertThat(findModule(modules, "test-platform-properties").getFlattenedBomModel()).isNull();
            assertThat(findModule(modules, "platform-app").getFlattenedBomModel()).isNull();
        }

        @Test
        void modulesWithoutThePluginHaveNoPlatformBomConfig() {
            ModuleInfo simple = findModule(parseProject("simple-jar"), "simple-jar");
            assertThat(simple.getPlatformPropertiesFileName()).isNull();
            assertThat(simple.getFlattenedBomModel()).isNull();
        }

        @Test
        void quarkusBuildGetsPlatformPropertiesFromReactorSourcesWhenNotInstalled(@TempDir Path home) {
            // nothing is installed in this local repository, so the properties can only come from the
            // sources of the reactor module that publishes them, filtered with that module's properties
            String originalHome = System.getProperty("user.home");
            try {
                System.setProperty("user.home", home.toString());
                ModuleInfo app = findModule(parseProject("platform-bom"), "platform-app");
                assertThat(app.getQuarkusBuildProperties()).containsEntry("platform.test.value", "from-pom");
            } finally {
                System.setProperty("user.home", originalHome);
            }
        }

        @Test
        void quarkusBuildPrefersTheInstalledPlatformProperties(@TempDir Path home) throws IOException {
            Path installed = home.resolve(".m2/repository/com/test/test-platform-properties/1.0.0");
            Files.createDirectories(installed);
            Files.writeString(installed.resolve("test-platform-properties-1.0.0.properties"),
                    "platform.test.value=installed\n");
            String originalHome = System.getProperty("user.home");
            try {
                System.setProperty("user.home", home.toString());
                ModuleInfo app = findModule(parseProject("platform-bom"), "platform-app");
                assertThat(app.getQuarkusBuildProperties()).containsEntry("platform.test.value", "installed");
            } finally {
                System.setProperty("user.home", originalHome);
            }
        }
    }

    @Nested
    class ExecGeneratorProject {

        static List<ModuleInfo> modules;

        @BeforeAll
        static void parse() {
            modules = parseProject("exec-generator");
        }

        @Test
        void detectsTheSourceGenerator() {
            ModuleInfo app = findModule(modules, "exec-generator-app");
            assertThat(app.getSourceGenerators()).hasSize(1);
            ModuleInfo.SourceGenerator generator = app.getSourceGenerators().get(0);
            assertThat(generator.mainClass()).isEqualTo("com.test.generator.MakeSources");
            assertThat(generator.skipWhen()).isEqualTo("${exec.skip}");
        }

        @Test
        void keepsPathsPortable() {
            ModuleInfo app = findModule(modules, "exec-generator-app");
            // the effective model has the absolute path: it must be turned back into a placeholder
            assertThat(app.getSourceGenerators().get(0).arguments())
                    .containsExactly("${project.build.directory}/generated-sources/gen", "from-generator");
            assertThat(app.getAddedSourceDirs()).containsExactly("${project.build.directory}/generated-sources/gen");
        }

        @Test
        void generatorClasspathPointsToTheReactorModule() {
            ModuleInfo app = findModule(modules, "exec-generator-app");
            ModuleInfo maker = findModule(modules, "exec-generator-maker");
            assertThat(app.getGeneratorClasspath()).hasSize(1);
            assertThat(app.getGeneratorClasspath().get(0))
                    .endsWith("/com/test/exec-generator-maker/1.0.0/exec-generator-maker-1.0.0.jar");
            // it is not a dependency of the app, so it must not leak on its compile classpath
            assertThat(app.getReactorDependencies()).doesNotContain(maker.getKey());
            assertThat(app.getCompileClasspath()).noneMatch(p -> p.contains("exec-generator-maker"));
        }

        @Test
        void otherModulesHaveNoGenerators() {
            ModuleInfo maker = findModule(modules, "exec-generator-maker");
            assertThat(maker.getSourceGenerators()).isEmpty();
            assertThat(maker.getGeneratorClasspath()).isEmpty();
            assertThat(maker.getAddedSourceDirs()).isEmpty();
        }
    }

    @Nested
    class ModuleDiscoveryGuard {

        static void pom(Path dir, String artifactId, String... modules) throws IOException {
            Files.createDirectories(dir);
            StringBuilder mods = new StringBuilder();
            for (String m : modules) {
                mods.append("<module>").append(m).append("</module>");
            }
            Files.writeString(dir.resolve("pom.xml"), "<project><modelVersion>4.0.0</modelVersion>"
                    + "<groupId>com.test</groupId><artifactId>" + artifactId + "</artifactId><version>1</version>"
                    + (modules.length > 0 ? "<packaging>pom</packaging><modules>" + mods + "</modules>" : "")
                    + "</project>");
        }

        @Test
        void discoveryOrderOfAMultiModuleProjectIsPinned() {
            assertThat(parseProject("multi-module")).extracting(ModuleInfo::getArtifactId)
                    .containsExactly("multi-module-parent", "core", "util",
                            "app");
        }

        @Test
        void selfReferencingModuleFailsClearlyInsteadOfLooping(@TempDir Path dir) throws IOException {
            pom(dir, "loop", ".");
            assertThatThrownBy(() -> new PomParser(dir, new DependencyResolver()).parseProject())
                    .isInstanceOf(PomParser.ModuleCycleException.class)
                    .hasMessageContaining("aggregation cycle");
        }

        @Test
        void moduleLeadingBackToAnAncestorFails(@TempDir Path dir) throws IOException {
            pom(dir, "root", "a");
            pom(dir.resolve("a"), "a", "..");
            assertThatThrownBy(() -> new PomParser(dir, new DependencyResolver()).parseProject())
                    .isInstanceOf(PomParser.ModuleCycleException.class);
        }

        @Test
        void moduleListedTwiceIsDiscoveredOnce(@TempDir Path dir) throws IOException {
            pom(dir, "root", "a", "b");
            pom(dir.resolve("a"), "a");
            pom(dir.resolve("b"), "b", "../a");
            PomParser parser = new PomParser(dir, new DependencyResolver());
            assertThat(parser.parseProject()).extracting(ModuleInfo::getArtifactId)
                    .containsExactly("root", "a", "b");
            assertThat(parser.getWarnings()).anyMatch(w -> w.contains("more than once"));
        }
    }
}
