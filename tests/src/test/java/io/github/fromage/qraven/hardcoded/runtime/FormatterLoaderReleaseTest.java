package io.github.fromage.qraven.hardcoded.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A formatter whose initialisation throws after its class loader was created must close that loader (issue #55). */
class FormatterLoaderReleaseTest {

    private static final class TrackingLoader extends URLClassLoader {
        boolean closed;

        TrackingLoader(URL[] urls) {
            super(urls, ClassLoader.getPlatformClassLoader());
        }

        @Override
        public void close() throws IOException {
            closed = true;
            super.close();
        }
    }

    private static final class TrackingHelper extends CodeStyleHelper {
        final List<TrackingLoader> loaders = new ArrayList<>();

        TrackingHelper(Path root, String jdtClasspath, String ktfmtClasspath) {
            super(root, jdtClasspath, ktfmtClasspath);
        }

        @Override
        URLClassLoader newClassLoader(URL[] urls) {
            TrackingLoader l = new TrackingLoader(urls);
            loaders.add(l);
            return l;
        }
    }

    /** Files that exist but contain no classes: the loader is created, then loadClass fails. */
    private static String emptyJars(Path dir, int n) throws IOException {
        List<String> paths = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Path jar = dir.resolve("fake" + i + ".jar");
            Files.write(jar, new byte[0]);
            paths.add(jar.toString());
        }
        return String.join(File.pathSeparator, paths);
    }

    @Test
    void jdtInitFailureClosesTheLoader(@TempDir Path root, @TempDir Path jars, @TempDir Path src) throws IOException {
        Path cfg = root.resolve("independent-projects/ide-config/src/main/resources/eclipse-format.xml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, "<profiles><profile><setting id=\"a\" value=\"1\"/></profile></profiles>\n");
        Files.writeString(src.resolve("T.java"), "class T {}\n");
        TrackingHelper helper = new TrackingHelper(root, emptyJars(jars, 4), null);

        assertThatThrownBy(() -> helper.formatJavaFiles(src))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Java formatter initialization failed");

        assertThat(helper.loaders).hasSize(1);
        assertThat(helper.loaders.get(0).closed).as("loader closed after the failed init").isTrue();
    }

    @Test
    void ktfmtInitFailureClosesTheLoader(@TempDir Path root, @TempDir Path jars, @TempDir Path src) throws IOException {
        Files.writeString(src.resolve("T.kt"), "fun f() = 1\n");
        TrackingHelper helper = new TrackingHelper(root, null, emptyJars(jars, 1));

        assertThatThrownBy(() -> helper.formatKotlinFiles(src))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ktfmt initialization failed");

        assertThat(helper.loaders).hasSize(1);
        assertThat(helper.loaders.get(0).closed).as("loader closed after the failed init").isTrue();
    }
}
