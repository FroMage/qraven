package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.runtime.ModulePaths;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;

/** The module path of a module with a module-info.java is chosen like maven-compiler-plugin does. */
class ModulePathsTest {

    private static Path moduleJar(Path dir, String jarName, String moduleInfo, String... packages) throws IOException {
        return moduleJar(dir, jarName, moduleInfo, null, packages);
    }

    private static Path moduleJar(Path dir, String jarName, String moduleInfo, Path modulePath, String... packages)
            throws IOException {
        Path src = Files.createDirectories(dir.resolve(jarName + "-src"));
        for (String pkg : packages) {
            Files.createDirectories(src.resolve(pkg));
            Files.writeString(src.resolve(pkg + "/C.java"), "package " + pkg + "; public class C {}\n");
        }
        Files.writeString(src.resolve("module-info.java"), moduleInfo);
        Path classes = Files.createDirectories(dir.resolve(jarName + "-classes"));
        List<String> args = new java.util.ArrayList<>(List.of("-d", classes.toString()));
        if (modulePath != null) args.addAll(List.of("--module-path", modulePath.toString()));
        try (var files = Files.walk(src)) {
            files.filter(p -> p.toString().endsWith(".java")).map(Path::toString).forEach(args::add);
        }
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new))).isZero();
        return jar(dir.resolve(jarName + ".jar"), classes, null);
    }

    private static Path plainJar(Path dir, String jarName, String automaticModuleName) throws IOException {
        Path classes = Files.createDirectories(dir.resolve(jarName + "-plain"));
        Files.writeString(classes.resolve("x.txt"), "x");
        return jar(dir.resolve(jarName + ".jar"), classes, automaticModuleName);
    }

    private static Path jar(Path jar, Path classes, String automaticModuleName) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (automaticModuleName != null) manifest.getMainAttributes().putValue("Automatic-Module-Name", automaticModuleName);
        try (OutputStream out = Files.newOutputStream(jar); JarOutputStream jos = new JarOutputStream(out, manifest);
             var files = Files.walk(classes)) {
            for (Path p : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                jos.putNextEntry(new JarEntry(classes.relativize(p).toString().replace('\\', '/')));
                Files.copy(p, jos);
                jos.closeEntry();
            }
        }
        return jar;
    }

    @Test
    void requiredModulesGoOnTheModulePathTransitivelyAndTheRestOnTheClassPath(@TempDir Path dir) throws Exception {
        Path base = moduleJar(dir, "base", "module base { exports p1; }", "p1");
        Path mid = moduleJar(dir, "mid", "module mid { requires transitive base; exports p2; }", base, "p2");
        Path unrelated = moduleJar(dir, "unrelated", "module unrelated { exports p3; }", "p3");
        Path automatic = plainJar(dir, "legacy-lib", "legacy.lib");
        Path plain = plainJar(dir, "plain-1.0", null);
        Path appInfo = dir.resolve("module-info.java");
        Files.writeString(appInfo, "module app { requires mid; requires static legacy.lib; }");

        ModulePaths.Result result = ModulePaths.resolve(appInfo, List.of(
                unrelated.toString(), mid.toString(), automatic.toString(), plain.toString(), base.toString()));

        assertThat(result.moduleName()).isEqualTo("app");
        assertThat(result.modulePath()).containsExactly(mid.toString(), automatic.toString(), base.toString());
        assertThat(result.classpath()).containsExactly(unrelated.toString(), plain.toString());
    }

    @Test
    void anExplodedModuleDirectoryIsAModule(@TempDir Path dir) throws Exception {
        Path lib = moduleJar(dir, "lib", "module lib { exports p1; }", "p1");
        Path exploded = dir.resolve("lib-classes");
        Path appInfo = dir.resolve("module-info.java");
        Files.writeString(appInfo, "module app { requires lib; }");

        ModulePaths.Result result = ModulePaths.resolve(appInfo, List.of(exploded.toString(), lib.toString()));

        // the first element of a module name wins, the other stays on the class path
        assertThat(result.modulePath()).containsExactly(exploded.toString());
        assertThat(result.classpath()).containsExactly(lib.toString());
    }

    /** The algorithm before descriptors were kept between the two passes: every element is described twice. */
    private static ModulePaths.Result oldResolve(String mainName, List<String> requiresOfMain, List<String> classpath) {
        java.util.Map<String, java.lang.module.ModuleDescriptor> byName = new java.util.HashMap<>();
        java.util.Map<String, String> pathOfName = new java.util.LinkedHashMap<>();
        for (String element : classpath) {
            var d = oldDescribe(Path.of(element));
            if (d != null && d.name() != null && !byName.containsKey(d.name())) {
                byName.put(d.name(), d);
                pathOfName.put(d.name(), element);
            }
        }
        java.util.Set<String> required = new java.util.HashSet<>();
        required.add(mainName);
        java.util.Deque<String> todo = new java.util.ArrayDeque<>(requiresOfMain);
        while (!todo.isEmpty()) {
            String name = todo.pop();
            var d = byName.get(name);
            if (d != null && required.add(name)) {
                for (var r : d.requires()) todo.push(r.name());
            }
        }
        List<String> modulePath = new java.util.ArrayList<>();
        List<String> remaining = new java.util.ArrayList<>();
        java.util.Set<String> collected = new java.util.HashSet<>();
        for (String element : classpath) {
            var d = oldDescribe(Path.of(element));
            if (d != null && required.contains(d.name()) && !d.name().equals(mainName) && collected.add(d.name())
                    && element.equals(pathOfName.get(d.name()))) {
                modulePath.add(element);
            } else {
                remaining.add(element);
            }
        }
        return new ModulePaths.Result(mainName, modulePath, remaining);
    }

    private static java.lang.module.ModuleDescriptor oldDescribe(Path element) {
        try {
            if (Files.isRegularFile(element)) {
                if (!element.getFileName().toString().endsWith(".jar")) return null;
            } else if (!Files.isRegularFile(element.resolve("module-info.class"))) {
                return null;
            }
            var found = java.lang.module.ModuleFinder.of(element).findAll();
            return found.size() == 1 ? found.iterator().next().descriptor() : null;
        } catch (java.lang.module.FindException | IllegalArgumentException e) {
            return null;
        }
    }

    @Test
    void resolveGivesTheSameResultAsDescribingEveryElementTwice(@TempDir Path dir) throws Exception {
        Path base = moduleJar(dir, "base", "module base { exports p1; }", "p1");
        Path mid = moduleJar(dir, "mid", "module mid { requires transitive base; exports p2; }", base, "p2");
        Path unrelated = moduleJar(dir, "unrelated", "module unrelated { exports p3; }", "p3");
        Path automatic = plainJar(dir, "legacy-lib", "legacy.lib");
        Path plain = plainJar(dir, "plain-1.0", null);
        Path versioned = plainJar(dir, "other-lib-2.1", null);
        Path bad = dir.resolve("bad.jar");
        Files.writeString(bad, "this is not a zip file");
        Path notJar = dir.resolve("notes.txt");
        Files.writeString(notJar, "x");
        Path exploded = dir.resolve("base-classes");
        Path missing = dir.resolve("missing.jar");
        Path appInfo = dir.resolve("module-info.java");
        Files.writeString(appInfo, "module app { requires mid; requires static legacy.lib; requires other.lib; }");

        List<String> classpath = List.of(unrelated.toString(), bad.toString(), mid.toString(), automatic.toString(),
                plain.toString(), notJar.toString(), exploded.toString(), base.toString(), missing.toString(),
                versioned.toString(), mid.toString());

        ModulePaths.Result actual = ModulePaths.resolve(appInfo, classpath);
        ModulePaths.Result expected = oldResolve("app", List.of("mid", "legacy.lib", "other.lib"), classpath);

        assertThat(actual).isEqualTo(expected);
        assertThat(actual.modulePath()).containsExactly(mid.toString(), automatic.toString(), exploded.toString(),
                versioned.toString());
        assertThat(actual.classpath()).contains(bad.toString(), base.toString());
    }
}
