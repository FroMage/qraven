package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.QravenCli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** A bootstrap module is stale for exactly what the incremental build would rebuild it for, a pom edit included. */
class BootstrapStatusTest {

    @TempDir
    Path home;

    private ModuleInfo module(Path baseDir, String packaging) throws Exception {
        Files.createDirectories(baseDir.resolve("src/main/java"));
        Files.writeString(baseDir.resolve("src/main/java/A.java"), "class A {}");
        Files.writeString(baseDir.resolve("pom.xml"), "<project/>");
        ModuleInfo m = new ModuleInfo();
        m.setGroupId("com.test");
        m.setArtifactId("boot");
        m.setVersion("1.0");
        m.setPackaging(packaging);
        m.setBaseDir(baseDir);
        m.setPomFile(baseDir.resolve("pom.xml"));
        m.setResourceDirs(List.of(new ModuleInfo.ResourceDir("src/main/resources", false, null)));
        return m;
    }

    private static void touch(Path file, long millis) throws Exception {
        Files.setLastModifiedTime(file, FileTime.fromMillis(millis));
    }

    private String status(ModuleInfo m) {
        String original = System.getProperty("user.home");
        try {
            System.setProperty("user.home", home.toString());
            return QravenCli.bootstrapStatus(m, new DependencyResolver());
        } finally {
            System.setProperty("user.home", original);
        }
    }

    @Test
    void pomEditOfJarModuleIsStale() throws Exception {
        Path baseDir = Files.createDirectories(home.resolve("project/boot"));
        ModuleInfo m = module(baseDir, "jar");
        Path installed = home.resolve(".m2/repository/com/test/boot/1.0/boot-1.0.jar");
        Files.createDirectories(installed.getParent());
        Files.writeString(installed, "jar");

        long now = System.currentTimeMillis();
        for (Path p : List.of(baseDir.resolve("src/main/java/A.java"), baseDir.resolve("src/main/java"),
                baseDir.resolve("src/main"), baseDir.resolve("src"), baseDir.resolve("pom.xml"))) {
            touch(p, now - 60_000);
        }
        touch(installed, now - 30_000);
        assertThat(status(m)).isNull();

        // only the pom is edited
        touch(baseDir.resolve("pom.xml"), now);
        assertThat(status(m)).isEqualTo("STALE");
    }

    @Test
    void sourceEditOfJarModuleIsStale() throws Exception {
        Path baseDir = Files.createDirectories(home.resolve("project/boot"));
        ModuleInfo m = module(baseDir, "jar");
        Path installed = home.resolve(".m2/repository/com/test/boot/1.0/boot-1.0.jar");
        Files.createDirectories(installed.getParent());
        Files.writeString(installed, "jar");

        long now = System.currentTimeMillis();
        for (Path p : List.of(baseDir.resolve("src/main/java/A.java"), baseDir.resolve("src/main/java"),
                baseDir.resolve("src/main"), baseDir.resolve("src"), baseDir.resolve("pom.xml"))) {
            touch(p, now - 60_000);
        }
        touch(installed, now - 30_000);
        assertThat(status(m)).isNull();

        touch(baseDir.resolve("src/main/java/A.java"), now);
        assertThat(status(m)).isEqualTo("STALE");
    }

    @Test
    void missingJarIsMissing() throws Exception {
        ModuleInfo m = module(Files.createDirectories(home.resolve("project/boot")), "jar");
        assertThat(status(m)).isEqualTo("MISSING");
    }
}
