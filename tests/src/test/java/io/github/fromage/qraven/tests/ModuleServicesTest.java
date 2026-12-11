package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.runtime.ModuleServices;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** module-services-plugin: provides directives of module-info.java become META-INF/services files. */
class ModuleServicesTest {

    @Test
    void writesServiceFilesFromProvidesDirectives(@TempDir Path dir) throws IOException {
        Path src = Files.createDirectories(dir.resolve("src"));
        Path classes = dir.resolve("classes");
        Files.writeString(src.resolve("module-info.java"), """
                module m {
                    requires foo;
                    // provides a.Commented with a.Nope;
                    provides a.Service with
                        b.One,
                        b.Two;
                    provides c.Other with d.Impl;
                }
                """);
        ModuleServices.generate(src, classes);
        assertThat(classes.resolve("META-INF/services/a.Service")).hasContent("b.One\nb.Two");
        assertThat(classes.resolve("META-INF/services/c.Other")).hasContent("d.Impl");
        assertThat(classes.resolve("META-INF/services/a.Commented")).doesNotExist();
    }

    @Test
    void keepsEntriesOfAnExistingServiceFile(@TempDir Path dir) throws IOException {
        Path src = Files.createDirectories(dir.resolve("src"));
        Path services = Files.createDirectories(dir.resolve("classes/META-INF/services"));
        Files.writeString(services.resolve("a.Service"), "x.Existing\n");
        Files.writeString(src.resolve("module-info.java"), "module m { provides a.Service with b.One; }");
        ModuleServices.generate(src, dir.resolve("classes"));
        assertThat(services.resolve("a.Service")).hasContent("x.Existing\nb.One");
    }
}
