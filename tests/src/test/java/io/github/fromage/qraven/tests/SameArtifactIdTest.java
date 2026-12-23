package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.BuildFileGenerator;
import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.PomParser;
import io.github.fromage.qraven.hardcoded.QravenCli;
import io.github.fromage.qraven.hardcoded.runtime.BuildOrchestrator;
import io.github.fromage.qraven.hardcoded.runtime.BuildRuntime;
import io.github.fromage.qraven.hardcoded.runtime.ModuleBuild;
import io.github.fromage.qraven.hardcoded.runtime.ModuleStates;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A reactor can hold two modules with the same artifactId under different groupIds. The module graph (dependencies,
 * parents, build order, cycle check, rebuild set, bootstrap detection) is keyed by {@code groupId:artifactId}, so
 * each of them is told apart from the other.
 * <p>
 * The fixture {@code same-artifact-id} is built so that mixing the two up changes the result: {@code one:common} is
 * a leaf, {@code one:lib} depends on it, {@code two:common} depends on {@code one:lib} and {@code app} on both
 * {@code common}. By artifactId, {@code lib -> common -> lib} was a dependency cycle.
 */
class SameArtifactIdTest {

    private static final String PARENT = "com.test:same-artifact-id-parent";
    private static final String ONE_COMMON = "com.test.one:common";
    private static final String ONE_LIB = "com.test.one:lib";
    private static final String TWO_COMMON = "com.test.two:common";
    private static final String APP = "com.test:app";

    /** Far in the future whatever the clock says, so that an edited file is newer than anything built. */
    private static final FileTime NEWER = FileTime.fromMillis(4_102_444_800_000L);

    @TempDir
    Path fixtures;

    @TempDir
    Path outputDir;

    private Path project;

    @BeforeEach
    void copyProject() throws IOException {
        project = TestProjects.copy("same-artifact-id", fixtures);
    }

    private List<ModuleInfo> parse() {
        return new PomParser(project, new DependencyResolver()).parseProject();
    }

    private static ModuleInfo find(List<ModuleInfo> modules, String key) {
        return modules.stream().filter(m -> m.getKey().equals(key)).findFirst()
                .orElseThrow(() -> new AssertionError("no module " + key));
    }

    private Path generate() throws IOException {
        DependencyResolver resolver = new DependencyResolver();
        PomParser parser = new PomParser(project, resolver);
        List<ModuleInfo> modules = parser.parseProject();
        BuildFileGenerator generator = new BuildFileGenerator(project, outputDir, 1, resolver);
        generator.generate(modules);
        generator.compileAndPackage();
        return outputDir.resolve("build.jar");
    }

    // ---------------------------------------------------------------- the parsed graph

    @Test
    void everyModuleHasItsOwnKey() {
        List<ModuleInfo> modules = parse();

        assertThat(modules).extracting(ModuleInfo::getKey)
                .containsExactlyInAnyOrder(PARENT, ONE_COMMON, ONE_LIB, TWO_COMMON, APP);
        assertThat(modules).extracting(ModuleInfo::getArtifactId).filteredOn("common"::equals).hasSize(2);
    }

    @Test
    void reactorDependenciesAreKeysNotArtifactIds() {
        List<ModuleInfo> modules = parse();

        assertThat(find(modules, ONE_COMMON).getReactorDependencies()).isEmpty();
        assertThat(find(modules, ONE_LIB).getReactorDependencies()).containsExactly(ONE_COMMON);
        assertThat(find(modules, TWO_COMMON).getReactorDependencies()).containsExactly(ONE_LIB);
        assertThat(find(modules, APP).getReactorDependencies()).containsExactlyInAnyOrder(ONE_COMMON, TWO_COMMON);
    }

    @Test
    void theParentIsBuiltFirstByKey() {
        List<ModuleInfo> modules = parse();

        for (String key : List.of(ONE_COMMON, ONE_LIB, TWO_COMMON, APP)) {
            ModuleInfo module = find(modules, key);
            assertThat(module.getParentKey()).isEqualTo(PARENT);
            assertThat(module.getBuildOrderReactorDependencies()).containsExactly(PARENT);
        }
    }

    // ---------------------------------------------------------------- the build graph

    /** The modules of the generated state, wired as the build wires them. */
    private Map<String, ModuleBuild> wired() throws IOException {
        DependencyResolver resolver = new DependencyResolver();
        PomParser parser = new PomParser(project, resolver);
        BuildFileGenerator generator = new BuildFileGenerator(project, outputDir, 1, resolver);
        generator.generate(parser.parseProject());

        ModuleStates states = GeneratedModules.open(outputDir);
        BuildRuntime runtime = new BuildRuntime(project);
        List<ModuleBuild> builds = new ArrayList<>();
        Map<String, ModuleBuild> byKey = new LinkedHashMap<>();
        for (String id : states.ids()) {
            ModuleBuild build = states.create(id, runtime);
            builds.add(build);
            byKey.put(build.key(), build);
        }
        assertThat(byKey).as("one build per module").hasSize(5);
        BuildOrchestrator.wireDependencies(builds, byKey);
        return byKey;
    }

    private static List<String> dependencyKeys(ModuleBuild module) {
        return module.getDependencies().stream().map(ModuleBuild::key).toList();
    }

    @Test
    void theBuildGraphWiresEachModuleToTheRightOne() throws Exception {
        Map<String, ModuleBuild> graph = wired();

        assertThat(dependencyKeys(graph.get(ONE_COMMON))).isEmpty();
        assertThat(dependencyKeys(graph.get(ONE_LIB))).containsExactly(ONE_COMMON);
        assertThat(dependencyKeys(graph.get(TWO_COMMON))).containsExactly(ONE_LIB);
        assertThat(dependencyKeys(graph.get(APP))).containsExactlyInAnyOrder(ONE_COMMON, TWO_COMMON);
        for (String key : List.of(ONE_COMMON, ONE_LIB, TWO_COMMON, APP)) {
            assertThat(graph.get(key).getBuildOrderDependencies()).containsExactly(graph.get(PARENT));
        }
    }

    @Test
    void sameNamedModulesAreNotACycle() throws Exception {
        Map<String, ModuleBuild> graph = wired();

        // keyed by artifactId alone, lib -> common -> lib
        BuildOrchestrator.checkForCycles(new ArrayList<>(graph.values()));
    }

    // ---------------------------------------------------------------- bootstrap detection

    @Test
    void bootstrapDetectionTellsTheSameNamedModulesApart() {
        List<ModuleInfo> modules = parse();

        // two:common needs one:lib, which needs one:common; everything needs the parent
        assertThat(keys(QravenCli.bootstrapClosure(modules, Set.of(TWO_COMMON))))
                .containsExactlyInAnyOrder(PARENT, ONE_COMMON, ONE_LIB, TWO_COMMON);
        // one:common needs nothing but the parent: two:common, of the same name, is not pulled in
        assertThat(keys(QravenCli.bootstrapClosure(modules, Set.of(ONE_COMMON))))
                .containsExactlyInAnyOrder(PARENT, ONE_COMMON);
        // a seed is a groupId:artifactId: the artifactId alone does not name a module
        assertThat(QravenCli.bootstrapClosure(modules, Set.of("common"))).isEmpty();
        assertThat(QravenCli.bootstrapClosure(modules, Set.of("com.other:common"))).isEmpty();
    }

    private static List<String> keys(List<ModuleInfo> modules) {
        return modules.stream().map(ModuleInfo::getKey).toList();
    }

    // ---------------------------------------------------------------- building

    private String runBuild(Path buildJar, List<String> jvmArgs, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(ProcessHandle.current().info().command().orElse("java"));
        cmd.add(TestEnv.HOME_ARG);
        cmd.addAll(jvmArgs);
        cmd.add("-jar");
        cmd.add(buildJar.toString());
        cmd.add("-Dno-progress");
        cmd.addAll(List.of(args));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(project.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            output = reader.lines().collect(Collectors.joining("\n"));
        }
        assertThat(process.waitFor()).as("Build exit code, output:\n%s", output).isEqualTo(0);
        return output;
    }

    @Test
    void theWholeReactorBuilds() throws Exception {
        Path buildJar = generate();

        String output = runBuild(buildJar, List.of());

        assertThat(output).contains("5 succeeded").contains("0 failed");
    }

    @Test
    void selectingAModuleByKeyBuildsThatOneAndOnlyItsOwnDependenciesWithAlsoMake() throws Exception {
        Path buildJar = generate();

        // one:common alone; two:common, which has the same artifactId, is not selected
        assertThat(runBuild(buildJar, List.of(), "-pl", ONE_COMMON)).contains("Filtered to 1 module");
        // two:common, its dependency one:lib, that one's one:common, and the parent
        assertThat(runBuild(buildJar, List.of(), "-pl", TWO_COMMON, "-am")).contains("Filtered to 4 modules");
        assertThat(runBuild(buildJar, List.of(), "-pl", ONE_COMMON, "-am")).contains("Filtered to 2 modules");
    }

    @Test
    void editingOneOfTheSameNamedModulesRebuildsOnlyItAndItsDependents() throws Exception {
        Path buildJar = generate();
        runBuild(buildJar, List.of());

        Path source = project.resolve("two-common/src/main/java/com/test/two/common/Shout.java");
        Files.writeString(source, Files.readString(source) + "\n// edited\n");
        Files.setLastModifiedTime(source, NEWER);

        String output = runBuild(buildJar, List.of("-Dqraven.explain-rebuild=true"), "-i");

        // changed on disk: two:common and no other
        assertThat(output).contains("[incremental] " + TWO_COMMON + ": ")
                .doesNotContain("[incremental] " + ONE_COMMON + ": ")
                .doesNotContain("[incremental] " + ONE_LIB + ": ");
        // rebuilt: it and app, which depends on it; one:common, one:lib and the parent are up to date
        assertThat(output).contains("5 succeeded (3 up-to-date)");
    }

    @Test
    void editingTheLeafRebuildsItsDependentsButNotTheModuleOfTheSameName() throws Exception {
        Path buildJar = generate();
        runBuild(buildJar, List.of());

        Path source = project.resolve("one-common/src/main/java/com/test/one/common/Greeting.java");
        Files.writeString(source, Files.readString(source) + "\n// edited\n");
        Files.setLastModifiedTime(source, NEWER);

        String output = runBuild(buildJar, List.of("-Dqraven.explain-rebuild=true"), "-i");

        assertThat(output).contains("[incremental] " + ONE_COMMON + ": ")
                .doesNotContain("[incremental] " + TWO_COMMON + ": ");
        // one:common, then everything that depends on it: one:lib, two:common (through lib), app; the parent stays
        assertThat(output).contains("5 succeeded (1 up-to-date)");
    }
}
