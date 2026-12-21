package io.github.fromage.qraven.hardcoded.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The Eclipse formatter config is read with a regex: a setting it cannot read must fail, never vanish. */
class EclipseFormatConfigTest {

    private static final String QUARKUS_CONFIG = "quarkus/independent-projects/ide-config/src/main/resources/eclipse-format.xml";

    private static String xml(String... settings) {
        return "<?xml version=\"1.0\"?>\n<profiles version=\"1\">\n<profile name=\"p\" version=\"1\">\n"
                + String.join("\n", settings) + "\n</profile>\n</profiles>\n";
    }

    private static Path write(Path dir, String content) throws IOException {
        Path f = dir.resolve("eclipse-format.xml");
        Files.writeString(f, content);
        return f;
    }

    @Test
    void wellFormedSettingsAreAllRead(@TempDir Path dir) throws IOException {
        Path f = write(dir, xml("<setting id=\"a\" value=\"1\"/>", "<setting id=\"b\" value=\"\"/>"));
        assertThat(CodeStyleHelper.parseEclipseFormatXml(f)).isEqualTo(Map.of("a", "1", "b", ""));
    }

    @Test
    void otherAttributeOrderFailsNamingFileAndCounts(@TempDir Path dir) throws IOException {
        Path f = write(dir, xml("<setting id=\"a\" value=\"1\"/>", "<setting value=\"2\" id=\"b\"/>"));
        assertThatThrownBy(() -> CodeStyleHelper.parseEclipseFormatXml(f))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(f.toString())
                .hasMessageContaining("2 <setting> tags")
                .hasMessageContaining("only 1 ");
    }

    @Test
    void spaceBeforeSelfClosingFails(@TempDir Path dir) throws IOException {
        Path f = write(dir, xml("<setting id=\"a\" value=\"1\" />"));
        assertThatThrownBy(() -> CodeStyleHelper.parseEclipseFormatXml(f))
                .hasMessageContaining("1 <setting> tags").hasMessageContaining("only 0 ");
    }

    @Test
    void extraAttributeFails(@TempDir Path dir) throws IOException {
        Path f = write(dir, xml("<setting id=\"a\" value=\"1\" extra=\"x\"/>", "<setting id=\"b\" value=\"&quot;\"/>"));
        assertThatThrownBy(() -> CodeStyleHelper.parseEclipseFormatXml(f))
                .hasMessageContaining("2 <setting> tags").hasMessageContaining("only 1 ");
    }

    @Test
    void failureSurfacesThroughTheFormatterWithoutNeedingJars(@TempDir Path root, @TempDir Path src) throws IOException {
        Path cfg = root.resolve("independent-projects/ide-config/src/main/resources/eclipse-format.xml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, xml("<setting value=\"2\" id=\"b\"/>"));
        Files.writeString(src.resolve("T.java"), "class T {}\n");
        CodeStyleHelper helper = new CodeStyleHelper(root, null, null);
        assertThatThrownBy(() -> helper.formatJavaFiles(src))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("initialization failed")
                .hasMessageContaining("1 <setting> tags");
    }

    @Test
    void theRealQuarkusConfigIsReadCompletely() throws IOException {
        // user.home is the isolated test home: look in the real one, named by the environment
        Path f = Path.of(System.getenv().getOrDefault("HOME", "/nonexistent")).resolve(QUARKUS_CONFIG);
        assumeTrue(Files.exists(f), "no Quarkus checkout at ~/quarkus");
        assertThat(CodeStyleHelper.parseEclipseFormatXml(f)).hasSize(317);
    }
}
