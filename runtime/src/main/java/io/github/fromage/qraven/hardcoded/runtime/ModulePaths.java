package io.github.fromage.qraven.hardcoded.runtime;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.DirectiveTree;
import com.sun.source.tree.ModuleTree;
import com.sun.source.tree.RequiresTree;
import com.sun.source.util.JavacTask;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.lang.module.FindException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decides which classpath elements go on javac's module path when a module has a {@code module-info.java}, the
 * way maven-compiler-plugin does through plexus-java's {@code LocationManager.resolvePaths}
 * (with {@code includeStatic}): the modules the main module requires, directly or transitively, go on the module
 * path, everything else stays on the class path.
 * <p>
 * A classpath element is a module if it is a jar or a directory with a {@code module-info.class}, or else an
 * automatic module if its manifest has an {@code Automatic-Module-Name} or its jar file name gives one. The
 * first element of a given module name wins.
 */
public final class ModulePaths {

    /** The name of the main module and the split of the classpath. */
    public record Result(String moduleName, List<String> modulePath, List<String> classpath) {}

    private ModulePaths() {
    }

    /** What the module-info.java requires (name to nothing else is needed) and its own name. */
    record Declaration(String name, List<String> requires) {}

    public static Result resolve(Path moduleInfoJava, List<String> classpath) throws IOException {
        Declaration main = parse(moduleInfoJava);

        Map<String, ModuleDescriptor> byName = new HashMap<>();
        Map<String, String> pathOfName = new LinkedHashMap<>();
        // each element is opened once, the descriptors are reused by the second pass
        ModuleDescriptor[] descriptors = new ModuleDescriptor[classpath.size()];
        for (int i = 0; i < descriptors.length; i++) {
            String element = classpath.get(i);
            ModuleDescriptor descriptor = describe(Path.of(element));
            descriptors[i] = descriptor;
            if (descriptor != null && descriptor.name() != null && !byName.containsKey(descriptor.name())) {
                byName.put(descriptor.name(), descriptor);
                pathOfName.put(descriptor.name(), element);
            }
        }

        // the modules reached by requires, transitively, whatever their modifiers (includeStatic)
        Set<String> required = new HashSet<>();
        required.add(main.name());
        Deque<String> todo = new ArrayDeque<>(main.requires());
        while (!todo.isEmpty()) {
            String name = todo.pop();
            ModuleDescriptor descriptor = byName.get(name);
            if (descriptor != null && required.add(name)) {
                for (ModuleDescriptor.Requires requires : descriptor.requires()) {
                    todo.push(requires.name());
                }
            }
        }

        List<String> modulePath = new ArrayList<>();
        List<String> remaining = new ArrayList<>();
        Set<String> collected = new HashSet<>();
        for (int i = 0; i < descriptors.length; i++) {
            String element = classpath.get(i);
            ModuleDescriptor descriptor = descriptors[i];
            // a module of the same name as the one being compiled (an earlier output) can't be on the module path
            if (descriptor != null && required.contains(descriptor.name())
                    && !descriptor.name().equals(main.name()) && collected.add(descriptor.name())
                    && element.equals(pathOfName.get(descriptor.name()))) {
                modulePath.add(element);
            } else {
                remaining.add(element);
            }
        }
        return new Result(main.name(), modulePath, remaining);
    }

    /** The module descriptor of a jar or exploded module, an automatic module for a plain jar, or null. */
    static ModuleDescriptor describe(Path element) {
        try {
            if (Files.isRegularFile(element)) {
                if (!element.getFileName().toString().endsWith(".jar")) return null;
            } else if (!Files.isRegularFile(element.resolve("module-info.class"))) {
                return null;
            }
            // for a directory with a module-info.class, an exploded module; for a jar, explicit or automatic
            Set<java.lang.module.ModuleReference> found = ModuleFinder.of(element).findAll();
            return found.size() == 1 ? found.iterator().next().descriptor() : null;
        } catch (FindException | IllegalArgumentException e) {
            // like plexus-java: an element whose module name can't be determined stays on the class path
            return null;
        }
    }

    static Declaration parse(Path moduleInfoJava) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, null)) {
            Iterable<? extends JavaFileObject> files = fm.getJavaFileObjects(moduleInfoJava);
            JavacTask task = (JavacTask) compiler.getTask(null, fm, null, List.of("-proc:none"), null, files);
            for (CompilationUnitTree unit : task.parse()) {
                ModuleTree module = unit.getModule();
                if (module == null) continue;
                List<String> requires = new ArrayList<>();
                for (DirectiveTree directive : module.getDirectives()) {
                    if (directive instanceof RequiresTree r) {
                        requires.add(r.getModuleName().toString());
                    }
                }
                return new Declaration(module.getName().toString(), requires);
            }
        }
        throw new IOException("No module declaration in " + moduleInfoJava);
    }
}
