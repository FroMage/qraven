package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.runtime.ModuleServices;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** module-services-plugin: the provides of module-info.class become META-INF/services files. */
class ModuleServicesTest {

    private static final String HEADER =
            "# NOTE: this file was generated from `module-info.class` by module-services-plugin\n";

    private static Path compileModule(Path dir) throws IOException {
        Path src = Files.createDirectories(dir.resolve("src"));
        Files.createDirectories(src.resolve("b"));
        Files.createDirectories(src.resolve("a"));
        Files.writeString(src.resolve("a/Service.java"), "package a; public interface Service {}\n");
        Files.writeString(src.resolve("a/Other.java"), "package a; public interface Other {}\n");
        Files.writeString(src.resolve("b/One.java"), "package b; public class One implements a.Service {}\n");
        Files.writeString(src.resolve("b/Two.java"),
                "package b; public class Two { public static class Nested implements a.Service {} }\n");
        Files.writeString(src.resolve("b/Impl.java"), "package b; public class Impl implements a.Other {}\n");
        Files.writeString(src.resolve("module-info.java"), """
                module m {
                    // provides a.Commented with b.Nope;
                    provides a.Service with b.One, b.Two.Nested;
                    provides a.Other with b.Impl;
                }
                """);
        Path classes = dir.resolve("classes");
        Files.createDirectories(classes);
        try (var files = Files.walk(src)) {
            List<String> args = new ArrayList<>(List.of("-d", classes.toString()));
            files.filter(p -> p.toString().endsWith(".java")).map(Path::toString).forEach(args::add);
            int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new));
            assertThat(rc).isZero();
        }
        return classes;
    }

    @Test
    void writesServiceFilesWithBinaryNamesAndHeader(@TempDir Path dir) throws Exception {
        Path classes = compileModule(dir);
        int count = ModuleServices.generate(classes, classes, Set.of());
        assertThat(count).isEqualTo(2);
        assertThat(classes.resolve("META-INF/services/a.Service")).hasContent((HEADER + "b.One\nb.Two$Nested").trim());
        assertThat(classes.resolve("META-INF/services/a.Other")).hasContent((HEADER + "b.Impl").trim());
    }

    @Test
    void excludesServicesAndOverwritesExistingFiles(@TempDir Path dir) throws Exception {
        Path classes = compileModule(dir);
        Path services = Files.createDirectories(classes.resolve("META-INF/services"));
        Files.writeString(services.resolve("a.Service"), "x.Stale\n");
        Path output = dir.resolve("output");
        assertThat(ModuleServices.generate(classes, output, Set.of("a.Other"))).isEqualTo(1);
        assertThat(output.resolve("META-INF/services/a.Service")).hasContent((HEADER + "b.One\nb.Two$Nested").trim());
        assertThat(output.resolve("META-INF/services/a.Other")).doesNotExist();
        assertThat(ModuleServices.generate(classes, classes, Set.of())).isEqualTo(2);
        assertThat(classes.resolve("META-INF/services/a.Service")).hasContent((HEADER + "b.One\nb.Two$Nested").trim());
    }

    @Test
    void nothingWithoutAModuleDescriptor(@TempDir Path dir) throws Exception {
        assertThat(ModuleServices.generate(dir, dir, Set.of())).isZero();
        assertThat(dir.resolve("META-INF")).doesNotExist();
    }
}
