package io.github.fromage.qraven.hardcoded.runtime;

import io.github.fromage.qraven.hardcoded.LocalRepository;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import org.jboss.jandex.AnnotationInstance;
import org.jboss.jandex.AnnotationValue;
import org.jboss.jandex.ArrayType;
import org.jboss.jandex.ClassInfo;
import org.jboss.jandex.DotName;
import org.jboss.jandex.FieldInfo;
import org.jboss.jandex.Index;
import org.jboss.jandex.Indexer;
import org.jboss.jandex.Type;

/**
 * Writes META-INF/maven/plugin.xml from the annotations of the compiled classes, like maven-plugin-plugin (which is
 * what the tests compare it with). It only runs for modules with the maven-plugin packaging, and only reads the class
 * files; what needs more is left out:
 * <ul>
 * <li>the descriptions (of the mojos and of the parameters) and the {@code @since} and {@code @deprecated} tags come
 * from the javadoc of the sources: they are empty, and a deprecated element has "No reason given";</li>
 * <li>{@code <dependencies>} is read from the classpath, which has the provided dependencies and not their scope, and
 * not what is not in the local repository (maven-plugin-plugin writes the compile and runtime ones of the project);</li>
 * <li>requiredJavaVersion is the one of the classes of the plugin, not of its dependencies.</li>
 * </ul>
 */
public class MavenPluginDescriptorGenerator {

    private static final DotName MOJO = DotName.createSimple("org.apache.maven.plugins.annotations.Mojo");
    private static final DotName PARAMETER = DotName.createSimple("org.apache.maven.plugins.annotations.Parameter");
    private static final DotName COMPONENT = DotName.createSimple("org.apache.maven.plugins.annotations.Component");
    private static final DotName DEPRECATED = DotName.createSimple("java.lang.Deprecated");
    /** What maven-plugin-plugin writes for a @Deprecated element without a javadoc @deprecated tag. */
    private static final String NO_REASON = "No reason given";
    private static final DotName EXECUTE = DotName.createSimple("org.apache.maven.plugins.annotations.Execute");

    public static void generate(Path classesDir, String groupId, String artifactId, String version,
            String projectName, String projectDescription, String mavenPrerequisite,
            List<String> classpath) throws IOException {
        int[] maxClassMajor = new int[1];
        Index index = buildIndex(classesDir, maxClassMajor);

        Collection<AnnotationInstance> mojos = index.getAnnotations(MOJO);
        if (mojos.isEmpty()) {
            return;
        }

        String goalPrefix = deriveGoalPrefix(artifactId);

        StringBuilder xml = new StringBuilder();
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n\n");
        xml.append("<plugin>\n");
        appendElement(xml, 2, "name", projectName != null ? projectName : artifactId);
        appendElement(xml, 2, "description", projectDescription != null ? projectDescription : "");
        appendElement(xml, 2, "groupId", groupId);
        appendElement(xml, 2, "artifactId", artifactId);
        appendElement(xml, 2, "version", version);
        appendElement(xml, 2, "goalPrefix", goalPrefix);
        appendElement(xml, 2, "isolatedRealm", "false");
        appendElement(xml, 2, "inheritedByDefault", "true");
        String requiredJava = requiredJavaVersion(maxClassMajor[0]);
        if (requiredJava != null) {
            appendElement(xml, 2, "requiredJavaVersion", requiredJava);
        }
        String requiredMaven = requiredMavenVersion(mavenPrerequisite, classpath);
        if (requiredMaven != null) {
            appendElement(xml, 2, "requiredMavenVersion", requiredMaven);
        }
        xml.append("  <mojos>\n");

        // sorted by goal, as maven-plugin-plugin does
        List<AnnotationInstance> sortedMojos = new ArrayList<>();
        for (AnnotationInstance mojoAnn : mojos) {
            if (mojoAnn.target().kind() == org.jboss.jandex.AnnotationTarget.Kind.CLASS) {
                sortedMojos.add(mojoAnn);
            }
        }
        sortedMojos.sort(Comparator.comparing(m -> stringValue(m, "name", ""), String::compareToIgnoreCase));
        Map<DotName, ClassInfo> external = new HashMap<>();
        for (AnnotationInstance mojoAnn : sortedMojos) {
            generateMojo(xml, index, mojoAnn.target().asClass(), mojoAnn, classpath, external);
        }

        xml.append("  </mojos>\n");

        generateDependencies(xml, classpath);

        xml.append("</plugin>\n");

        Path pluginXml = classesDir.resolve("META-INF").resolve("maven").resolve("plugin.xml");
        Files.createDirectories(pluginXml.getParent());
        try (OutputStream os = Files.newOutputStream(pluginXml)) {
            os.write(xml.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Indexes the classes, and sets {@code maxClassMajor[0]} to the highest class file major version among them. */
    private static Index buildIndex(Path classesDir, int[] maxClassMajor) throws IOException {
        Indexer indexer = new Indexer();
        try (var stream = Files.walk(classesDir)) {
            for (Path classFile : stream.filter(p -> p.toString().endsWith(".class")).toList()) {
                byte[] bytes = Files.readAllBytes(classFile);
                // like maven-plugin-plugin, which does not look at the classes with a dash in their path
                if (bytes.length >= 8 && classesDir.relativize(classFile).toString().indexOf('-') < 0) {
                    maxClassMajor[0] = Math.max(maxClassMajor[0], ((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff));
                }
                indexer.index(new java.io.ByteArrayInputStream(bytes));
            }
        }
        return indexer.complete();
    }

    /**
     * What maven-plugin-plugin calls the required Java version: the one of the highest class file version, "1.8" for
     * 52 and "9" and above from 53. It looks at the classes of the dependencies as well, which is not done here (it
     * would read every class of every jar of the classpath): the version is the one of the classes of the plugin.
     */
    private static String requiredJavaVersion(int classMajor) {
        if (classMajor < 45) return null;
        return classMajor <= 52 ? "1." + (classMajor - 44) : String.valueOf(classMajor - 44);
    }

    /**
     * The {@code prerequisites/maven} of the pom or else the version of the Maven plugin API of the classpath, as
     * maven-plugin-plugin does.
     */
    private static String requiredMavenVersion(String mavenPrerequisite, List<String> classpath) {
        if (mavenPrerequisite != null && !mavenPrerequisite.isBlank()) {
            return mavenPrerequisite;
        }
        if (classpath != null) {
            for (String path : classpath) {
                GAV gav = parseGAVFromPath(path);
                if (gav != null && gav.groupId.equals("org.apache.maven")
                        && (gav.artifactId.equals("maven-plugin-api") || gav.artifactId.equals("maven-api-core"))) {
                    return gav.version;
                }
            }
        }
        return null;
    }

    private static void generateMojo(StringBuilder xml, Index index, ClassInfo mojoClass,
            AnnotationInstance mojoAnn, List<String> classpath, Map<DotName, ClassInfo> external) {
        String goal = stringValue(mojoAnn, "name", "");
        String phase = enumValue(mojoAnn, "defaultPhase", "NONE");
        String depResolution = enumValue(mojoAnn, "requiresDependencyResolution", "NONE");
        String instantiation = enumValue(mojoAnn, "instantiationStrategy", "PER_LOOKUP");
        String executionStrategy = stringValue(mojoAnn, "executionStrategy", "once-per-session");
        boolean requiresProject = boolValue(mojoAnn, "requiresProject", true);
        boolean requiresReports = boolValue(mojoAnn, "requiresReports", false);
        boolean aggregator = boolValue(mojoAnn, "aggregator", false);
        boolean requiresDirectInvocation = boolValue(mojoAnn, "requiresDirectInvocation", false);
        boolean requiresOnline = boolValue(mojoAnn, "requiresOnline", false);
        boolean inheritByDefault = boolValue(mojoAnn, "inheritByDefault", true);
        boolean threadSafe = boolValue(mojoAnn, "threadSafe", false);

        xml.append("    <mojo>\n");
        appendElement(xml, 6, "goal", goal);

        // no <description>: it comes from the javadoc, which is not read (see the class comment)
        if (!"NONE".equals(depResolution)) {
            appendElement(xml, 6, "requiresDependencyResolution", resolutionScopeToString(depResolution));
        }

        appendElement(xml, 6, "requiresDirectInvocation", String.valueOf(requiresDirectInvocation));
        appendElement(xml, 6, "requiresProject", String.valueOf(requiresProject));
        appendElement(xml, 6, "requiresReports", String.valueOf(requiresReports));
        appendElement(xml, 6, "aggregator", String.valueOf(aggregator));
        appendElement(xml, 6, "requiresOnline", String.valueOf(requiresOnline));
        appendElement(xml, 6, "inheritedByDefault", String.valueOf(inheritByDefault));

        if (!"NONE".equals(phase)) {
            appendElement(xml, 6, "phase", phaseToString(phase));
        }

        // @Execute of the mojo or of its closest superclass that has one
        AnnotationInstance execute = null;
        for (ClassInfo c = mojoClass; c != null && execute == null; c = superClass(index, c, classpath, external)) {
            execute = c.declaredAnnotation(EXECUTE);
        }
        if (execute != null) {
            String executePhase = enumValue(execute, "phase", "NONE");
            executePhase = "NONE".equals(executePhase) ? stringValue(execute, "customPhase", "") : phaseToString(executePhase);
            if (!executePhase.isEmpty()) {
                appendElement(xml, 6, "executePhase", executePhase);
            }
            String executeGoal = stringValue(execute, "goal", "");
            if (!executeGoal.isEmpty()) {
                appendElement(xml, 6, "executeGoal", executeGoal);
            }
            String executeLifecycle = stringValue(execute, "lifecycle", "");
            if (!executeLifecycle.isEmpty()) {
                appendElement(xml, 6, "executeLifecycle", executeLifecycle);
            }
        }

        appendElement(xml, 6, "implementation", mojoClass.name().toString());
        appendElement(xml, 6, "language", "java");
        appendElement(xml, 6, "instantiationStrategy", instantiationToString(instantiation));
        appendElement(xml, 6, "executionStrategy", executionStrategy);
        if (mojoClass.declaredAnnotation(DEPRECATED) != null) {
            appendElement(xml, 6, "deprecated", NO_REASON);
        }
        appendElement(xml, 6, "threadSafe", String.valueOf(threadSafe));

        // by field name, as maven-plugin-plugin sorts them; a field of a subclass replaces the one of a superclass
        Map<String, ParameterInfo> parameters = new TreeMap<>();
        Map<String, ComponentInfo> components = new TreeMap<>();
        collectFieldsFromHierarchy(index, mojoClass, parameters, components, classpath, external);

        xml.append("      <parameters>\n");
        for (ParameterInfo p : parameters.values()) {
            xml.append("        <parameter>\n");
            appendElement(xml, 10, "name", p.name);
            if (p.alias != null && !p.alias.isEmpty()) {
                appendElement(xml, 10, "alias", p.alias);
            }
            appendElement(xml, 10, "type", p.type);
            if (p.deprecated) {
                appendElement(xml, 10, "deprecated", NO_REASON);
            }
            appendElement(xml, 10, "required", String.valueOf(p.required));
            appendElement(xml, 10, "editable", String.valueOf(!p.readonly));
            appendElement(xml, 10, "description", "");
            xml.append("        </parameter>\n");
        }
        xml.append("      </parameters>\n");

        // only the parameters with a default value or a property, as maven-plugin-plugin does
        List<ParameterInfo> configured = new ArrayList<>();
        for (ParameterInfo p : parameters.values()) {
            if (!p.defaultValue.isEmpty() || !p.property.isEmpty()) {
                configured.add(p);
            }
        }
        if (!configured.isEmpty()) {
            xml.append("      <configuration>\n");
        }
        for (ParameterInfo p : configured) {
            String name = p.name;
            xml.append("        <").append(name);
            xml.append(" implementation=\"").append(escapeXml(p.type)).append("\"");
            if (!p.defaultValue.isEmpty()) {
                xml.append(" default-value=\"").append(escapeXml(p.defaultValue)).append("\"");
            }
            xml.append(">");
            if (!p.property.isEmpty()) {
                xml.append("${").append(escapeXml(p.property)).append("}");
            }
            xml.append("</").append(name).append(">\n");
        }
        if (!configured.isEmpty()) {
            xml.append("      </configuration>\n");
        }

        if (!components.isEmpty()) {
            xml.append("      <requirements>\n");
            for (ComponentInfo c : components.values()) {
                xml.append("        <requirement>\n");
                appendElement(xml, 10, "role", c.role);
                if (c.hint != null && !c.hint.isEmpty()) {
                    appendElement(xml, 10, "role-hint", c.hint);
                }
                appendElement(xml, 10, "field-name", c.fieldName);
                xml.append("        </requirement>\n");
            }
            xml.append("      </requirements>\n");
        }

        xml.append("    </mojo>\n");
    }

    private static void collectFieldsFromHierarchy(Index index, ClassInfo classInfo,
            Map<String, ParameterInfo> parameters, Map<String, ComponentInfo> components,
            List<String> classpath, Map<DotName, ClassInfo> external) {
        if (classInfo == null) return;

        ClassInfo superClass = superClass(index, classInfo, classpath, external);
        if (superClass != null) {
            collectFieldsFromHierarchy(index, superClass, parameters, components, classpath, external);
        }

        for (FieldInfo field : classInfo.fields()) {
            AnnotationInstance paramAnn = field.annotation(PARAMETER);
            if (paramAnn != null) {
                ParameterInfo info = new ParameterInfo();
                info.type = fieldTypeName(field);
                info.required = boolValue(paramAnn, "required", false);
                info.readonly = boolValue(paramAnn, "readonly", false);
                info.defaultValue = stringValue(paramAnn, "defaultValue", "");
                info.property = stringValue(paramAnn, "property", "");
                String name = stringValue(paramAnn, "name", "");
                if (name.isEmpty()) {
                    name = field.name();
                }
                info.alias = stringValue(paramAnn, "alias", "");
                info.name = name;
                info.deprecated = field.hasAnnotation(DEPRECATED);
                parameters.put(field.name(), info);
                continue;
            }

            AnnotationInstance compAnn = field.annotation(COMPONENT);
            if (compAnn != null) {
                ComponentInfo info = new ComponentInfo();
                AnnotationValue roleValue = compAnn.value("role");
                if (roleValue != null) {
                    info.role = roleValue.asClass().name().toString();
                } else {
                    info.role = fieldTypeName(field);
                }
                info.hint = stringValue(compAnn, "hint", "");
                info.fieldName = field.name();
                components.put(field.name(), info);
            }
        }
    }

    /** The superclass, from the index or else from the classpath (another module or a jar); null when not found. */
    private static ClassInfo superClass(Index index, ClassInfo classInfo, List<String> classpath,
            Map<DotName, ClassInfo> external) {
        DotName superName = classInfo.superName();
        if (superName == null || superName.toString().equals("java.lang.Object")) {
            return null;
        }
        ClassInfo superClass = index.getClassByName(superName);
        if (superClass == null) {
            if (!external.containsKey(superName)) {
                external.put(superName, loadFromClasspath(superName, classpath));
            }
            superClass = external.get(superName);
        }
        return superClass;
    }

    private static ClassInfo loadFromClasspath(DotName name, List<String> classpath) {
        if (classpath == null) return null;
        String resource = name.toString().replace('.', '/') + ".class";
        for (String entry : classpath) {
            Path p = Path.of(entry);
            try {
                if (Files.isDirectory(p)) {
                    Path f = p.resolve(resource);
                    if (Files.isRegularFile(f)) {
                        try (InputStream is = Files.newInputStream(f)) {
                            return Index.singleClass(is);
                        }
                    }
                } else if (Files.isRegularFile(p) && entry.endsWith(".jar")) {
                    try (JarFile jar = new JarFile(p.toFile())) {
                        JarEntry e = jar.getJarEntry(resource);
                        if (e != null) {
                            try (InputStream is = jar.getInputStream(e)) {
                                return Index.singleClass(is);
                            }
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                // unreadable entry: keep looking
            }
        }
        return null;
    }

    private static String fieldTypeName(FieldInfo field) {
        return typeName(field.type());
    }

    /** The type as maven-plugin-plugin writes it: generics erased, arrays as {@code java.lang.String[]}. */
    private static String typeName(Type type) {
        if (type.kind() == Type.Kind.ARRAY) {
            ArrayType array = type.asArrayType();
            return typeName(array.elementType()) + "[]".repeat(array.deepDimensions());
        }
        return type.name().toString();
    }

    private static void generateDependencies(StringBuilder xml, List<String> classpath) {
        xml.append("  <dependencies>\n");
        if (classpath != null) {
            for (String path : classpath) {
                GAV gav = parseGAVFromPath(path);
                if (gav != null) {
                    xml.append("    <dependency>\n");
                    appendElement(xml, 6, "groupId", gav.groupId);
                    appendElement(xml, 6, "artifactId", gav.artifactId);
                    appendElement(xml, 6, "type", "jar");
                    appendElement(xml, 6, "version", gav.version);
                    xml.append("    </dependency>\n");
                }
            }
        }
        xml.append("  </dependencies>\n");
    }

    /**
     * The coordinates of a jar of the local repository
     * ({@code .../repository/org/acme/lib/1.0/lib-1.0.jar} is org.acme:lib:1.0); null for any other path.
     */
    static GAV parseGAVFromPath(String path) {
        String normalized = path.replace('\\', '/');
        // relative to the local repository (-Dmaven.repo.local), else to the last /repository/
        String localRepo = LocalRepository.prefix().replace('\\', '/');
        String relative;
        if (normalized.startsWith(localRepo)) {
            relative = normalized.substring(localRepo.length());
        } else {
            int repo = normalized.lastIndexOf("/repository/");
            if (repo < 0) return null;
            relative = normalized.substring(repo + "/repository/".length());
        }
        String[] parts = relative.split("/");
        int n = parts.length;
        // group/.../artifactId/version/artifactId-version[-classifier].jar
        if (n < 4 || !parts[n - 1].endsWith(".jar")) return null;
        String artifactId = parts[n - 3];
        String version = parts[n - 2];
        if (!parts[n - 1].startsWith(artifactId + "-" + version)) return null;
        return new GAV(String.join(".", java.util.Arrays.copyOfRange(parts, 0, n - 3)), artifactId, version);
    }

    private static String deriveGoalPrefix(String artifactId) {
        if (artifactId.endsWith("-maven-plugin")) {
            return artifactId.substring(0, artifactId.length() - "-maven-plugin".length());
        }
        if (artifactId.startsWith("maven-") && artifactId.endsWith("-plugin")) {
            return artifactId.substring("maven-".length(), artifactId.length() - "-plugin".length());
        }
        return artifactId;
    }

    private static String resolutionScopeToString(String enumName) {
        return switch (enumName) {
            case "COMPILE" -> "compile";
            case "RUNTIME" -> "runtime";
            case "TEST" -> "test";
            case "COMPILE_PLUS_RUNTIME" -> "compile+runtime";
            case "RUNTIME_PLUS_SYSTEM" -> "runtime+system";
            default -> "";
        };
    }

    private static String phaseToString(String enumName) {
        return enumName.toLowerCase().replace('_', '-');
    }

    private static String instantiationToString(String enumName) {
        return switch (enumName) {
            case "PER_LOOKUP" -> "per-lookup";
            case "SINGLETON" -> "singleton";
            case "KEEP_ALIVE" -> "keep-alive";
            default -> "per-lookup";
        };
    }

    private static String stringValue(AnnotationInstance ann, String name, String defaultVal) {
        AnnotationValue v = ann.value(name);
        return v != null ? v.asString() : defaultVal;
    }

    private static boolean boolValue(AnnotationInstance ann, String name, boolean defaultVal) {
        AnnotationValue v = ann.value(name);
        return v != null ? v.asBoolean() : defaultVal;
    }

    private static String enumValue(AnnotationInstance ann, String name, String defaultVal) {
        AnnotationValue v = ann.value(name);
        return v != null ? v.asEnum() : defaultVal;
    }

    private static void appendElement(StringBuilder sb, int indent, String element, String value) {
        sb.append(" ".repeat(indent))
                .append("<").append(element).append(">")
                .append(escapeXml(value))
                .append("</").append(element).append(">\n");
    }

    private static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private static class ParameterInfo {
        String name;
        boolean deprecated;
        String type;
        boolean required;
        boolean readonly;
        String defaultValue;
        String property;
        String alias;
    }

    private static class ComponentInfo {
        String role;
        String hint;
        String fieldName;
    }

    record GAV(String groupId, String artifactId, String version) {}
}
