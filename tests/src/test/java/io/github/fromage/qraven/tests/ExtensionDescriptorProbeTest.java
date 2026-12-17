package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.runtime.ExtensionDescriptorGenerator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExtensionDescriptorProbeTest {

    private static final String DESCRIPTOR = "META-INF/quarkus-extension.properties";

    private static Path jar(Path dir, String name, String... entries) throws IOException {
        Path p = dir.resolve(name);
        try (OutputStream os = Files.newOutputStream(p); ZipOutputStream zos = new ZipOutputStream(os)) {
            for (String e : entries) {
                zos.putNextEntry(new ZipEntry(e));
                if (!e.endsWith("/")) {
                    zos.write("x=y\n".getBytes());
                }
                zos.closeEntry();
            }
        }
        return p;
    }

    /** The previous implementation: mount the jar as a zip file system and test for the entry. */
    private static boolean viaFileSystem(Path jar) throws IOException {
        try (FileSystem fs = FileSystems.newFileSystem(jar)) {
            return Files.exists(fs.getPath("").resolve(DESCRIPTOR));
        }
    }

    @Test
    void probeMatchesFileSystemLookup(@TempDir Path tmp) throws Exception {
        Path with = jar(tmp, "with.jar", "META-INF/", DESCRIPTOR, "a/B.class");
        Path withoutDirEntries = jar(tmp, "no-dir-entries.jar", DESCRIPTOR);
        Path without = jar(tmp, "without.jar", "META-INF/MANIFEST.MF", "a/B.class");
        Path nested = jar(tmp, "nested.jar", "BOOT-INF/classes/" + DESCRIPTOR, "other/" + DESCRIPTOR);
        Path otherFile = jar(tmp, "other.jar", "META-INF/quarkus-extension.yaml");
        Path empty = jar(tmp, "empty.jar", "a/");

        for (Path p : new Path[] { with, withoutDirEntries, without, nested, otherFile, empty }) {
            assertThat(ExtensionDescriptorGenerator.jarHasExtensionDescriptor(p))
                    .as(p.getFileName().toString())
                    .isEqualTo(viaFileSystem(p));
        }
        assertThat(ExtensionDescriptorGenerator.jarHasExtensionDescriptor(with)).isTrue();
        assertThat(ExtensionDescriptorGenerator.jarHasExtensionDescriptor(withoutDirEntries)).isTrue();
        assertThat(ExtensionDescriptorGenerator.jarHasExtensionDescriptor(without)).isFalse();
        assertThat(ExtensionDescriptorGenerator.jarHasExtensionDescriptor(nested)).isFalse();
        assertThat(ExtensionDescriptorGenerator.jarHasExtensionDescriptor(otherFile)).isFalse();
    }

    @Test
    void missingAndCorruptJarsFailWithIOException(@TempDir Path tmp) throws Exception {
        Path missing = tmp.resolve("missing.jar");
        assertThatThrownBy(() -> ExtensionDescriptorGenerator.jarHasExtensionDescriptor(missing))
                .isInstanceOf(NoSuchFileException.class);
        assertThatThrownBy(() -> viaFileSystem(missing)).isInstanceOf(IOException.class);

        Path corrupt = tmp.resolve("corrupt.jar");
        Files.writeString(corrupt, "this is not a zip file");
        assertThatThrownBy(() -> ExtensionDescriptorGenerator.jarHasExtensionDescriptor(corrupt))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> viaFileSystem(corrupt)).isInstanceOf(IOException.class);
    }
}
