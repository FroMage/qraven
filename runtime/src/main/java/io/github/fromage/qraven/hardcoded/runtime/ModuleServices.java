package io.github.fromage.qraven.hardcoded.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What {@code io.github.dmlloyd.maven:module-services-plugin:generate} does: write a {@code META-INF/services}
 * file for every {@code provides X with A, B;} directive of {@code module-info.java}, so that the module also
 * works on the class path. Qraven doesn't compile {@code module-info.java}, so it reads the directives from
 * the source.
 */
public final class ModuleServices {

    private static final Pattern PROVIDES = Pattern.compile("\\bprovides\\s+([\\w.$]+)\\s+with\\s+([^;]*);");

    private ModuleServices() {
    }

    public static void generate(Path sourceDir, Path classesDir) throws IOException {
        Path moduleInfo = sourceDir.resolve("module-info.java");
        if (!Files.isRegularFile(moduleInfo)) return;
        for (Map.Entry<String, List<String>> e : parseProvides(Files.readString(moduleInfo)).entrySet()) {
            Path file = classesDir.resolve("META-INF/services").resolve(e.getKey());
            Set<String> lines = new LinkedHashSet<>();
            if (Files.isRegularFile(file)) {
                for (String line : Files.readAllLines(file)) {
                    if (!line.isBlank()) lines.add(line.trim());
                }
            }
            lines.addAll(e.getValue());
            Files.createDirectories(file.getParent());
            Files.writeString(file, String.join("\n", lines) + "\n");
        }
    }

    /** Service name to implementation class names, from the {@code provides} directives. */
    public static Map<String, List<String>> parseProvides(String source) {
        String code = stripComments(source);
        Map<String, List<String>> result = new TreeMap<>();
        Matcher m = PROVIDES.matcher(code);
        while (m.find()) {
            List<String> impls = new ArrayList<>();
            for (String impl : m.group(2).split(",")) {
                if (!impl.isBlank()) impls.add(impl.trim());
            }
            result.computeIfAbsent(m.group(1), k -> new ArrayList<>()).addAll(impls);
        }
        return result;
    }

    private static String stripComments(String s) {
        return s.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\\n]*", " ");
    }
}
