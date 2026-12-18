package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.BuildFileGenerator;
import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.PomParser;
import io.github.fromage.qraven.hardcoded.runtime.BuildRuntime;
import io.github.fromage.qraven.hardcoded.runtime.ModuleBuild;

import org.apache.maven.model.Model;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Flattened poms are told apart by groupId, written and read through the same name. */
class FlattenedPomsTest {

    private static final Path PROJECT = BuildFileGeneratorTest.TEST_PROJECTS.resolve("simple-jar");

    private static ModuleInfo bomOf(ModuleInfo template, String groupId, String marker) {
        ModuleInfo m = new ModuleInfo();
        m.setGroupId(groupId);
        m.setArtifactId(template.getArtifactId());
        m.setVersion(template.getVersion());
        m.setPackaging("pom");
        m.setBaseDir(template.getBaseDir());
        m.setPomFile(template.getPomFile());
        Model flattened = new Model();
        flattened.setGroupId(groupId);
        flattened.setArtifactId(template.getArtifactId());
        flattened.setVersion(template.getVersion());
        flattened.setDescription(marker);
        m.setFlattenedBomModel(flattened);
        return m;
    }

    private static List<ModuleInfo> twoBomsWithTheSameArtifactIdAndVersion() throws Exception {
        List<ModuleInfo> parsed = new PomParser(PROJECT, new DependencyResolver()).parseProject();
        List<ModuleInfo> modules = new ArrayList<>();
        modules.add(bomOf(parsed.get(0), "org.one", "first"));
        modules.add(bomOf(parsed.get(0), "org.two", "second"));
        return modules;
    }

    @Test
    void sameArtifactIdAndVersionInTwoGroupsAreReadBackEach(@TempDir Path out) throws Exception {
        List<ModuleInfo> modules = twoBomsWithTheSameArtifactIdAndVersion();

        new BuildFileGenerator(PROJECT, out, 1, new DependencyResolver()).generate(modules, "build");

        var states = GeneratedModules.open(out);
        BuildRuntime runtime = new BuildRuntime(Path.of(".").toAbsolutePath());
        ModuleBuild one = states.create("org.one:" + modules.get(0).getArtifactId(), runtime);
        ModuleBuild two = states.create("org.two:" + modules.get(0).getArtifactId(), runtime);
        assertThat(one.flattenedPomFile()).isNotEqualTo(two.flattenedPomFile());
        assertThat(Files.readString(Path.of(one.flattenedPomFile()))).contains("<groupId>org.one</groupId>")
                .contains("first").doesNotContain("second");
        assertThat(Files.readString(Path.of(two.flattenedPomFile()))).contains("<groupId>org.two</groupId>")
                .contains("second").doesNotContain("first");
    }

    @Test
    void staleFlattenedPomsAreRemovedAndCurrentOnesKept(@TempDir Path out) throws Exception {
        List<ModuleInfo> modules = twoBomsWithTheSameArtifactIdAndVersion();
        new BuildFileGenerator(PROJECT, out, 1, new DependencyResolver()).generate(modules, "build");
        String artifactId = modules.get(0).getArtifactId();
        Path dir = out.resolve("flattened-poms");
        Path legacy = Files.writeString(dir.resolve(artifactId + "-1.0.pom"), "<project/>");
        Path gone = Files.createDirectories(dir.resolve("org.gone")).resolve("gone-1.0.pom");
        Files.writeString(gone, "<project/>");

        // org.two is no longer a module
        BuildFileGenerator.removeStaleFlattenedPoms(out, List.of(modules.get(0)));

        assertThat(legacy).doesNotExist();
        assertThat(gone.getParent()).doesNotExist();
        assertThat(dir.resolve("org.two")).doesNotExist();
        assertThat(dir.resolve("org.one").resolve(artifactId + "-" + modules.get(0).getVersion() + ".pom")).exists();
    }
}
