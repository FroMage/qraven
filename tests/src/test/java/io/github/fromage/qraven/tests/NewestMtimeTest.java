package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.runtime.ModuleBuild;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class NewestMtimeTest {

    @TempDir
    Path dir;

    @Test
    void readableTreeReturnsRealMtime() throws Exception {
        Files.writeString(dir.resolve("A.java"), "class A {}");
        assertThat(ModuleBuild.newestMtime(dir)).isGreaterThan(0).isLessThan(Long.MAX_VALUE);
    }

    @Test
    void unreadableEntryCountsAsChanged() throws Exception {
        Files.writeString(dir.resolve("A.java"), "class A {}");
        // Dangling symlink: readAttributes follows links and throws, without relying on chmod
        Files.createSymbolicLink(dir.resolve("broken"), dir.resolve("does-not-exist"));
        assertThat(ModuleBuild.newestMtime(dir)).isEqualTo(Long.MAX_VALUE);
    }
}
