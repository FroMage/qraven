package io.github.fromage.qraven.hardcoded;

import org.apache.maven.model.Model;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.apache.maven.model.io.xpp3.MavenXpp3Writer;

import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Encodes a {@link ModuleInfo} as CBOR, with explicit code per type and no reflection. The encoding is compact:
 * <ul>
 * <li>a module is an array of its fields in field-name order, a nested record an array of its components in
 * declaration order, with no field names;</li>
 * <li>every string is a reference into a table shared by all modules, since the same jar paths and
 * coordinates appear in hundreds of modules;</li>
 * <li>lists and sets are arrays and maps are maps, in iteration order; null is null.</li>
 * </ul>
 * Supported types: String, boolean, Path, Maven's Model (stored as its XML), List and Set of String or of the
 * records nested in ModuleInfo, Map with String keys and String or Set of String values, and those records. Decoding
 * gives ArrayLists, LinkedHashSets and LinkedHashMaps, and a null stays null.
 * <p>
 * The layout depends on the fields, so {@link #schemaHash()} identifies it: stored data is only valid for the
 * schema that wrote it. The hash is derived from the structure of ModuleInfo and its records by reflection, once per
 * process, so a change of structure invalidates the stored states, and a change not mirrored in this class is caught
 * by the tests.
 */
final class ModuleStateCodec {

    private ModuleStateCodec() {
    }

    /** Strings in first-use order, so the table is deterministic for a deterministic input. */
    static final class Strings {
        private final Map<String, Integer> index = new LinkedHashMap<>();

        int of(String s) {
            Integer i = index.get(s);
            if (i == null) {
                i = index.size();
                index.put(s, i);
            }
            return i;
        }

        List<String> list() {
            return new ArrayList<>(index.keySet());
        }
    }

    private static final Map<Class<?>, List<Field>> FIELDS = new ConcurrentHashMap<>();

    /** The persisted fields of a class, sorted by name so the layout doesn't depend on declaration order. */
    private static List<Field> fields(Class<?> cls) {
        return FIELDS.computeIfAbsent(cls, c -> {
            List<Field> fields = new ArrayList<>();
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && !Modifier.isTransient(f.getModifiers())) {
                    f.setAccessible(true);
                    fields.add(f);
                }
            }
            fields.sort(Comparator.comparing(Field::getName));
            return fields;
        });
    }

    // ------------------------------------------------------------------ schema

    private static final class Schema {
        static final String HASH = computeSchemaHash();
    }

    /** The hash of the layout, computed reflectively on first use and kept. */
    static String schemaHash() {
        return Schema.HASH;
    }

    private static String computeSchemaHash() {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(describe(ModuleInfo.class).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A description of the layout: field names and types, recursively. */
    static String describe(Type type) {
        Class<?> raw = raw(type);
        if (raw == String.class) {
            return "S";
        }
        if (raw == boolean.class || raw == Boolean.class) {
            return "Z";
        }
        if (Path.class.isAssignableFrom(raw)) {
            return "P";
        }
        if (raw == Model.class) {
            return "M";
        }
        if (List.class.isAssignableFrom(raw)) {
            return "L<" + describe(typeArgument(type, 0)) + ">";
        }
        if (Set.class.isAssignableFrom(raw)) {
            return "E<" + describe(typeArgument(type, 0)) + ">";
        }
        if (Map.class.isAssignableFrom(raw)) {
            if (raw(typeArgument(type, 0)) != String.class) {
                throw unsupported(type);
            }
            return "D<" + describe(typeArgument(type, 1)) + ">";
        }
        if (raw.isRecord()) {
            StringBuilder sb = new StringBuilder("R{");
            for (RecordComponent c : raw.getRecordComponents()) {
                sb.append(c.getName()).append(':').append(describe(c.getGenericType())).append(',');
            }
            return sb.append('}').toString();
        }
        if (raw == ModuleInfo.class) {
            StringBuilder sb = new StringBuilder("O{");
            for (Field f : fields(raw)) {
                sb.append(f.getName()).append(':').append(describe(f.getGenericType())).append(',');
            }
            return sb.append('}').toString();
        }
        throw unsupported(type);
    }

    // ------------------------------------------------------------------ encoding
    //
    // Hand-written, no reflection. The layout is the one the reflective codec produced (pinned byte for byte by
    // StateStoreGoldenTest against that codec, kept in the tests as the oracle): ModuleInfo is an array of its
    // fields in field-name order, each nested record an array of its components in declaration order. Adding a
    // field or a record component means adding it here, at the position its name (ModuleInfo) or its declaration
    // (record) gives it; StateStoreCodecCoverageTest fails until that is done.

    /** Writes one value; the writer handles null itself. */
    private interface Enc<T> {
        void write(Cbor.Writer w, Strings strings, T value);
    }

    /** Reads one value; the reader handles null itself. */
    private interface Dec<T> {
        T read(Cbor.Reader r, String[] strings);
    }

    static byte[] encode(ModuleInfo module, Strings strings) {
        Cbor.Writer w = new Cbor.Writer();
        encodeModuleInfo(w, strings, module);
        return w.toByteArray();
    }

    static ModuleInfo decode(Cbor.Reader r, String[] strings) {
        return decodeModuleInfo(r, strings);
    }

    private static void encodeModuleInfo(Cbor.Writer w, Strings strings, ModuleInfo m) {
        if (m == null) {
            w.nul();
            return;
        }
        w.array(100);
        strs(w, strings, m.getAddedSourceDirs());
        stringMap(w, strings, m.getAllReactorExtensionDeployments());
        strs(w, strings, m.getAnnotationProcessorPaths());
        w.bool(m.isAntlrVisitor());
        w.bool(m.isApCacheable());
        str(w, strings, m.getArtifactId());
        path(w, strings, m.getBaseDir());
        strs(w, strings, m.getBuildOrderReactorDependencies());
        strs(w, strings, m.getCompileClasspath());
        strs(w, strings, m.getCompilerArgs());
        list(w, strings, m.getCopyResources(), ModuleStateCodec::encodeCopyResources);
        strs(w, strings, m.getDeclaredAnnotationProcessorPaths());
        strs(w, strings, m.getDeclaredTestAnnotationProcessorPaths());
        strs(w, strings, m.getDeploymentClasspath());
        strs(w, strings, m.getExtensionConditionalDependencies());
        strs(w, strings, m.getExtensionConditionalDevDependencies());
        strs(w, strings, m.getExtensionDependencyCondition());
        stringMap(w, strings, m.getExtensionDescriptorProperties());
        stringMap(w, strings, m.getExtensionDevProperties());
        strs(w, strings, m.getExtensionExcludedArtifacts());
        strs(w, strings, m.getExtensionLesserPriorityArtifacts());
        str(w, strings, m.getExtensionMinimumJavaVersion());
        strs(w, strings, m.getExtensionModelDeps());
        strs(w, strings, m.getExtensionParentFirstArtifacts());
        str(w, strings, m.getExtensionProjectDescription());
        str(w, strings, m.getExtensionProjectName());
        strs(w, strings, m.getExtensionProvidesCapabilities());
        strs(w, strings, m.getExtensionReactorGAs());
        strs(w, strings, m.getExtensionRequiresCapabilities());
        strs(w, strings, m.getExtensionRunnerParentFirstArtifacts());
        str(w, strings, m.getExtensionScmUrl());
        str(w, strings, m.getExtensionValidationSkipWhen());
        stringMap(w, strings, m.getFilterProperties());
        model(w, strings, m.getFlattenedBomModel());
        str(w, strings, m.getFormatterPluginVersion());
        str(w, strings, m.getGenerateCodeSkipWhen());
        strs(w, strings, m.getGeneratorClasspath());
        strs(w, strings, m.getGeneratorPluginDependencies());
        str(w, strings, m.getGroupId());
        str(w, strings, m.getGrpcVersion());
        w.bool(m.isHasAntlrSources());
        w.bool(m.isHasCodeGenProviders());
        w.bool(m.isHasEnforcerPlugin());
        w.bool(m.isHasExtensionPlugin());
        w.bool(m.isHasGenerateCodeGoal());
        w.bool(m.isHasGenerateCodeTestsGoal());
        w.bool(m.isHasImpsortPlugin());
        w.bool(m.isHasJavaSources());
        w.bool(m.isHasKotlinSources());
        w.bool(m.isHasProtobufSources());
        w.bool(m.isHasQuarkusBuildPlugin());
        w.bool(m.isHasSisuPlugin());
        w.bool(m.isHasSpotlessPlugin());
        w.bool(m.isHasTestJarGoal());
        w.bool(m.isHasTestJavaSources());
        w.bool(m.isHasTestKotlinSources());
        w.bool(m.isHasTestProtobufSources());
        stringMap(w, strings, m.getInputPomHashes());
        list(w, strings, m.getJarExecutions(), ModuleStateCodec::encodeJarExecution);
        str(w, strings, m.getKotlinApiVersion());
        strs(w, strings, m.getKotlinCompilerPlugins());
        str(w, strings, m.getKotlinLanguageVersion());
        strs(w, strings, m.getKotlinPluginOptions());
        str(w, strings, m.getKotlinVersion());
        stringMap(w, strings, m.getManifestEntries());
        list(w, strings, m.getModuleServices(), ModuleStateCodec::encodeModuleServicesExecution);
        w.bool(m.isNeedsJandexIndex());
        strs(w, strings, m.getOptionalClasspathEntries());
        strs(w, strings, m.getOptionalReactorDependencies());
        str(w, strings, m.getPackaging());
        str(w, strings, m.getParentArtifactId());
        str(w, strings, m.getParentGroupId());
        stringMap(w, strings, m.getPlatformDescriptor());
        str(w, strings, m.getPlatformPropertiesFileName());
        path(w, strings, m.getPomFile());
        str(w, strings, m.getProjectDescription());
        str(w, strings, m.getProjectMavenPrerequisite());
        str(w, strings, m.getProjectName());
        str(w, strings, m.getProtobufGrpcPluginVersion());
        str(w, strings, m.getProtobufProtocVersion());
        w.bool(m.isProtobufUsesGrpc());
        w.bool(m.isProtobufUsesMutiny());
        str(w, strings, m.getProtocVersion());
        stringMap(w, strings, m.getQuarkusBuildProperties());
        str(w, strings, m.getQuarkusBuildSkipWhen());
        str(w, strings, m.getQuarkusGrpcVersion());
        strs(w, strings, m.getReactorDependencies());
        stringSetMap(w, strings, m.getReactorDependencyExclusions());
        list(w, strings, m.getResourceDirs(), ModuleStateCodec::encodeResourceDir);
        strs(w, strings, m.getRuntimeExtensionArtifacts());
        list(w, strings, m.getShadeExecutions(), ModuleStateCodec::encodeShadeExecution);
        list(w, strings, m.getSourceGenerators(), ModuleStateCodec::encodeSourceGenerator);
        str(w, strings, m.getSpotlessPluginVersion());
        strs(w, strings, m.getTestAnnotationProcessorPaths());
        w.bool(m.isTestApCacheable());
        strs(w, strings, m.getTestCompileClasspath());
        strs(w, strings, m.getTestCompilerArgs());
        strs(w, strings, m.getTestJarReactorDependencies());
        strs(w, strings, m.getTestReactorDependencies());
        str(w, strings, m.getVersion());
    }

    private static ModuleInfo decodeModuleInfo(Cbor.Reader r, String[] t) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        expectLength(r.array(), 100, ModuleInfo.class);
        ModuleInfo m = new ModuleInfo();
        m.setAddedSourceDirs(stringList(r, t));
        m.setAllReactorExtensionDeployments(stringMap(r, t));
        m.setAnnotationProcessorPaths(stringList(r, t));
        m.setAntlrVisitor(bool(r));
        m.setApCacheable(bool(r));
        m.setArtifactId(string(r, t));
        m.setBaseDir(path(r, t));
        m.setBuildOrderReactorDependencies(stringList(r, t));
        m.setCompileClasspath(stringList(r, t));
        m.setCompilerArgs(stringList(r, t));
        m.setCopyResources(list(r, t, ModuleStateCodec::decodeCopyResources));
        m.setDeclaredAnnotationProcessorPaths(stringList(r, t));
        m.setDeclaredTestAnnotationProcessorPaths(stringList(r, t));
        m.setDeploymentClasspath(stringList(r, t));
        m.setExtensionConditionalDependencies(stringList(r, t));
        m.setExtensionConditionalDevDependencies(stringList(r, t));
        m.setExtensionDependencyCondition(stringList(r, t));
        m.setExtensionDescriptorProperties(stringMap(r, t));
        m.setExtensionDevProperties(stringMap(r, t));
        m.setExtensionExcludedArtifacts(stringList(r, t));
        m.setExtensionLesserPriorityArtifacts(stringList(r, t));
        m.setExtensionMinimumJavaVersion(string(r, t));
        m.setExtensionModelDeps(stringList(r, t));
        m.setExtensionParentFirstArtifacts(stringList(r, t));
        m.setExtensionProjectDescription(string(r, t));
        m.setExtensionProjectName(string(r, t));
        m.setExtensionProvidesCapabilities(stringList(r, t));
        m.setExtensionReactorGAs(stringList(r, t));
        m.setExtensionRequiresCapabilities(stringList(r, t));
        m.setExtensionRunnerParentFirstArtifacts(stringList(r, t));
        m.setExtensionScmUrl(string(r, t));
        m.setExtensionValidationSkipWhen(string(r, t));
        m.setFilterProperties(stringMap(r, t));
        m.setFlattenedBomModel(model(r, t));
        m.setFormatterPluginVersion(string(r, t));
        m.setGenerateCodeSkipWhen(string(r, t));
        m.setGeneratorClasspath(stringList(r, t));
        m.setGeneratorPluginDependencies(stringList(r, t));
        m.setGroupId(string(r, t));
        m.setGrpcVersion(string(r, t));
        m.setHasAntlrSources(bool(r));
        m.setHasCodeGenProviders(bool(r));
        m.setHasEnforcerPlugin(bool(r));
        m.setHasExtensionPlugin(bool(r));
        m.setHasGenerateCodeGoal(bool(r));
        m.setHasGenerateCodeTestsGoal(bool(r));
        m.setHasImpsortPlugin(bool(r));
        m.setHasJavaSources(bool(r));
        m.setHasKotlinSources(bool(r));
        m.setHasProtobufSources(bool(r));
        m.setHasQuarkusBuildPlugin(bool(r));
        m.setHasSisuPlugin(bool(r));
        m.setHasSpotlessPlugin(bool(r));
        m.setHasTestJarGoal(bool(r));
        m.setHasTestJavaSources(bool(r));
        m.setHasTestKotlinSources(bool(r));
        m.setHasTestProtobufSources(bool(r));
        m.setInputPomHashes(stringMap(r, t));
        m.setJarExecutions(list(r, t, ModuleStateCodec::decodeJarExecution));
        m.setKotlinApiVersion(string(r, t));
        m.setKotlinCompilerPlugins(stringList(r, t));
        m.setKotlinLanguageVersion(string(r, t));
        m.setKotlinPluginOptions(stringList(r, t));
        m.setKotlinVersion(string(r, t));
        m.setManifestEntries(stringMap(r, t));
        m.setModuleServices(list(r, t, ModuleStateCodec::decodeModuleServicesExecution));
        m.setNeedsJandexIndex(bool(r));
        m.setOptionalClasspathEntries(stringSet(r, t));
        m.setOptionalReactorDependencies(stringSet(r, t));
        m.setPackaging(string(r, t));
        m.setParentArtifactId(string(r, t));
        m.setParentGroupId(string(r, t));
        m.setPlatformDescriptor(stringMap(r, t));
        m.setPlatformPropertiesFileName(string(r, t));
        m.setPomFile(path(r, t));
        m.setProjectDescription(string(r, t));
        m.setProjectMavenPrerequisite(string(r, t));
        m.setProjectName(string(r, t));
        m.setProtobufGrpcPluginVersion(string(r, t));
        m.setProtobufProtocVersion(string(r, t));
        m.setProtobufUsesGrpc(bool(r));
        m.setProtobufUsesMutiny(bool(r));
        m.setProtocVersion(string(r, t));
        m.setQuarkusBuildProperties(stringMap(r, t));
        m.setQuarkusBuildSkipWhen(string(r, t));
        m.setQuarkusGrpcVersion(string(r, t));
        m.setReactorDependencies(stringList(r, t));
        m.setReactorDependencyExclusions(stringSetMap(r, t));
        m.setResourceDirs(list(r, t, ModuleStateCodec::decodeResourceDir));
        m.setRuntimeExtensionArtifacts(stringList(r, t));
        m.setShadeExecutions(list(r, t, ModuleStateCodec::decodeShadeExecution));
        m.setSourceGenerators(list(r, t, ModuleStateCodec::decodeSourceGenerator));
        m.setSpotlessPluginVersion(string(r, t));
        m.setTestAnnotationProcessorPaths(stringList(r, t));
        m.setTestApCacheable(bool(r));
        m.setTestCompileClasspath(stringList(r, t));
        m.setTestCompilerArgs(stringList(r, t));
        m.setTestJarReactorDependencies(stringList(r, t));
        m.setTestReactorDependencies(stringList(r, t));
        m.setVersion(string(r, t));
        return m;
    }

    private static void encodeModuleServicesExecution(Cbor.Writer w, Strings strings,
            ModuleInfo.ModuleServicesExecution v) {
        if (v == null) {
            w.nul();
            return;
        }
        w.array(5);
        str(w, strings, v.id());
        str(w, strings, v.classesDirectory());
        str(w, strings, v.outputDirectory());
        strs(w, strings, v.excludeServices());
        str(w, strings, v.skip());
    }

    private static ModuleInfo.ModuleServicesExecution decodeModuleServicesExecution(Cbor.Reader r, String[] t) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        expectLength(r.array(), 5, ModuleInfo.ModuleServicesExecution.class);
        return new ModuleInfo.ModuleServicesExecution(string(r, t), string(r, t), string(r, t), stringList(r, t),
                string(r, t));
    }

    private static void encodeCopyResources(Cbor.Writer w, Strings strings, ModuleInfo.CopyResources v) {
        if (v == null) {
            w.nul();
            return;
        }
        w.array(3);
        str(w, strings, v.id());
        str(w, strings, v.outputDirectory());
        list(w, strings, v.resources(), ModuleStateCodec::encodeResourceDir);
    }

    private static ModuleInfo.CopyResources decodeCopyResources(Cbor.Reader r, String[] t) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        expectLength(r.array(), 3, ModuleInfo.CopyResources.class);
        return new ModuleInfo.CopyResources(string(r, t), string(r, t),
                list(r, t, ModuleStateCodec::decodeResourceDir));
    }

    private static void encodeResourceDir(Cbor.Writer w, Strings strings, ModuleInfo.ResourceDir v) {
        if (v == null) {
            w.nul();
            return;
        }
        w.array(5);
        str(w, strings, v.directory());
        w.bool(v.filtering());
        str(w, strings, v.targetPath());
        strs(w, strings, v.includes());
        strs(w, strings, v.excludes());
    }

    private static ModuleInfo.ResourceDir decodeResourceDir(Cbor.Reader r, String[] t) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        expectLength(r.array(), 5, ModuleInfo.ResourceDir.class);
        return new ModuleInfo.ResourceDir(string(r, t), bool(r), string(r, t), stringList(r, t), stringList(r, t));
    }

    private static void encodeSourceGenerator(Cbor.Writer w, Strings strings, ModuleInfo.SourceGenerator v) {
        if (v == null) {
            w.nul();
            return;
        }
        w.array(3);
        str(w, strings, v.mainClass());
        strs(w, strings, v.arguments());
        str(w, strings, v.skipWhen());
    }

    private static ModuleInfo.SourceGenerator decodeSourceGenerator(Cbor.Reader r, String[] t) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        expectLength(r.array(), 3, ModuleInfo.SourceGenerator.class);
        return new ModuleInfo.SourceGenerator(string(r, t), stringList(r, t), string(r, t));
    }

    private static void encodeShadeExecution(Cbor.Writer w, Strings strings, ModuleInfo.ShadeExecution v) {
        if (v == null) {
            w.nul();
            return;
        }
        w.array(6);
        str(w, strings, v.id());
        w.bool(v.attached());
        str(w, strings, v.classifier());
        strs(w, strings, v.includeArtifacts());
        list(w, strings, v.filters(), ModuleStateCodec::encodeShadeFilter);
        str(w, strings, v.mainClass());
    }

    private static ModuleInfo.ShadeExecution decodeShadeExecution(Cbor.Reader r, String[] t) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        expectLength(r.array(), 6, ModuleInfo.ShadeExecution.class);
        return new ModuleInfo.ShadeExecution(string(r, t), bool(r), string(r, t), stringList(r, t),
                list(r, t, ModuleStateCodec::decodeShadeFilter), string(r, t));
    }

    private static void encodeShadeFilter(Cbor.Writer w, Strings strings, ModuleInfo.ShadeFilter v) {
        if (v == null) {
            w.nul();
            return;
        }
        w.array(2);
        str(w, strings, v.artifact());
        strs(w, strings, v.excludes());
    }

    private static ModuleInfo.ShadeFilter decodeShadeFilter(Cbor.Reader r, String[] t) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        expectLength(r.array(), 2, ModuleInfo.ShadeFilter.class);
        return new ModuleInfo.ShadeFilter(string(r, t), stringList(r, t));
    }

    private static void encodeJarExecution(Cbor.Writer w, Strings strings, ModuleInfo.JarExecution v) {
        if (v == null) {
            w.nul();
            return;
        }
        w.array(6);
        str(w, strings, v.id());
        str(w, strings, v.classifier());
        str(w, strings, v.classesDirectory());
        strs(w, strings, v.includes());
        strs(w, strings, v.excludes());
        w.bool(v.skipIfEmpty());
    }

    private static ModuleInfo.JarExecution decodeJarExecution(Cbor.Reader r, String[] t) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        expectLength(r.array(), 6, ModuleInfo.JarExecution.class);
        return new ModuleInfo.JarExecution(string(r, t), string(r, t), string(r, t), stringList(r, t),
                stringList(r, t), bool(r));
    }

    // ---- value encoders: null is CBOR null, a string is a reference into the shared table

    private static void str(Cbor.Writer w, Strings strings, String s) {
        if (s == null) {
            w.nul();
        } else {
            w.uint(strings.of(s));
        }
    }

    private static void path(Cbor.Writer w, Strings strings, Path p) {
        if (p == null) {
            w.nul();
        } else {
            w.uint(strings.of(p.toString()));
        }
    }

    private static void model(Cbor.Writer w, Strings strings, Model m) {
        if (m == null) {
            w.nul();
        } else {
            w.uint(strings.of(toXml(m)));
        }
    }

    /** A List or Set of strings, in iteration order. */
    private static void strs(Cbor.Writer w, Strings strings, Collection<String> c) {
        if (c == null) {
            w.nul();
            return;
        }
        w.array(c.size());
        for (String s : c) {
            str(w, strings, s);
        }
    }

    private static <T> void list(Cbor.Writer w, Strings strings, List<T> c, Enc<T> element) {
        if (c == null) {
            w.nul();
            return;
        }
        w.array(c.size());
        for (T o : c) {
            element.write(w, strings, o);
        }
    }

    private static void stringMap(Cbor.Writer w, Strings strings, Map<String, String> m) {
        if (m == null) {
            w.nul();
            return;
        }
        w.map(m.size());
        for (Map.Entry<String, String> e : m.entrySet()) {
            w.uint(strings.of(e.getKey()));
            str(w, strings, e.getValue());
        }
    }

    private static void stringSetMap(Cbor.Writer w, Strings strings, Map<String, Set<String>> m) {
        if (m == null) {
            w.nul();
            return;
        }
        w.map(m.size());
        for (Map.Entry<String, Set<String>> e : m.entrySet()) {
            w.uint(strings.of(e.getKey()));
            strs(w, strings, e.getValue());
        }
    }

    // ------------------------------------------------------------------ decoding helpers

    /** A boolean; a null there is a malformed state, refused like a null stored into a primitive. */
    private static boolean bool(Cbor.Reader r) {
        if (r.peekNull()) {
            throw new IllegalArgumentException("null where a boolean is expected");
        }
        return r.bool();
    }

    /** A string reference that may be null. */
    private static String string(Cbor.Reader r, String[] strings) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        return ref(r, strings);
    }

    /** A string reference that can't be null (a map key). */
    private static String ref(Cbor.Reader r, String[] strings) {
        long index = r.uint();
        if (index >= strings.length) {
            throw new IllegalStateException("string reference " + index + " is outside the table");
        }
        return strings[(int) index];
    }

    private static Path path(Cbor.Reader r, String[] strings) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        return Path.of(ref(r, strings));
    }

    private static Model model(Cbor.Reader r, String[] strings) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        return fromXml(ref(r, strings));
    }

    private static List<String> stringList(Cbor.Reader r, String[] strings) {
        return list(r, strings, ModuleStateCodec::string);
    }

    private static Set<String> stringSet(Cbor.Reader r, String[] strings) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        int n = r.array();
        Set<String> c = new LinkedHashSet<>();
        for (int i = 0; i < n; i++) {
            c.add(string(r, strings));
        }
        return c;
    }

    private static <T> List<T> list(Cbor.Reader r, String[] strings, Dec<T> element) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        int n = r.array();
        List<T> c = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            c.add(element.read(r, strings));
        }
        return c;
    }

    private static Map<String, String> stringMap(Cbor.Reader r, String[] strings) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        int n = r.map();
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            String key = ref(r, strings);
            m.put(key, string(r, strings));
        }
        return m;
    }

    private static Map<String, Set<String>> stringSetMap(Cbor.Reader r, String[] strings) {
        if (r.peekNull()) {
            r.nul();
            return null;
        }
        int n = r.map();
        Map<String, Set<String>> m = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            String key = ref(r, strings);
            m.put(key, stringSet(r, strings));
        }
        return m;
    }

    private static void expectLength(int actual, int expected, Class<?> cls) {
        if (actual != expected) {
            throw new IllegalStateException(cls.getSimpleName() + " has " + actual + " fields, expected " + expected);
        }
    }

    // ------------------------------------------------------------------ text dump

    /** A readable JSON rendering of a module, for debugging. */
    static String toJson(ModuleInfo module) {
        StringBuilder sb = new StringBuilder();
        json(module, sb, 0);
        return sb.append('\n').toString();
    }

    private static void json(Object value, StringBuilder sb, int indent) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            quote(s, sb);
        } else if (value instanceof Boolean || value instanceof Number) {
            sb.append(value);
        } else if (value instanceof Path p) {
            quote(p.toString(), sb);
        } else if (value instanceof Model m) {
            quote(toXml(m), sb);
        } else if (value instanceof Collection<?> c) {
            if (c.isEmpty()) {
                sb.append("[]");
                return;
            }
            sb.append("[\n");
            int i = 0;
            for (Object o : c) {
                pad(sb, indent + 1);
                json(o, sb, indent + 1);
                sb.append(++i < c.size() ? ",\n" : "\n");
            }
            pad(sb, indent);
            sb.append(']');
        } else if (value instanceof Map<?, ?> m) {
            if (m.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append("{\n");
            int i = 0;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                pad(sb, indent + 1);
                quote(String.valueOf(e.getKey()), sb);
                sb.append(": ");
                json(e.getValue(), sb, indent + 1);
                sb.append(++i < m.size() ? ",\n" : "\n");
            }
            pad(sb, indent);
            sb.append('}');
        } else if (value.getClass().isRecord()) {
            RecordComponent[] components = value.getClass().getRecordComponents();
            sb.append("{\n");
            for (int i = 0; i < components.length; i++) {
                pad(sb, indent + 1);
                quote(components[i].getName(), sb);
                sb.append(": ");
                json(get(components[i], value), sb, indent + 1);
                sb.append(i + 1 < components.length ? ",\n" : "\n");
            }
            pad(sb, indent);
            sb.append('}');
        } else if (value instanceof ModuleInfo) {
            List<Field> fields = fields(ModuleInfo.class);
            sb.append("{\n");
            for (int i = 0; i < fields.size(); i++) {
                pad(sb, indent + 1);
                quote(fields.get(i).getName(), sb);
                sb.append(": ");
                json(get(fields.get(i), value), sb, indent + 1);
                sb.append(i + 1 < fields.size() ? ",\n" : "\n");
            }
            pad(sb, indent);
            sb.append('}');
        } else {
            throw unsupported(value.getClass());
        }
    }

    private static void pad(StringBuilder sb, int indent) {
        sb.append("  ".repeat(indent));
    }

    private static void quote(String s, StringBuilder sb) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    // ------------------------------------------------------------------ reflection helpers (schema hash and text dump only)

    private static Class<?> raw(Type type) {
        if (type instanceof Class<?> c) {
            return c;
        }
        if (type instanceof ParameterizedType p) {
            return (Class<?>) p.getRawType();
        }
        throw unsupported(type);
    }

    private static Type typeArgument(Type type, int index) {
        if (type instanceof ParameterizedType p) {
            return p.getActualTypeArguments()[index];
        }
        throw new IllegalArgumentException("raw collection type without type arguments: " + type);
    }

    private static Object get(Field f, Object target) {
        try {
            return f.get(target);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object get(RecordComponent c, Object target) {
        try {
            var accessor = c.getAccessor();
            accessor.setAccessible(true);
            return accessor.invoke(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static IllegalArgumentException unsupported(Type type) {
        return new IllegalArgumentException("unsupported type in the module state: " + type
                + " (supported: String, boolean, Path, Model, List, Set, Map<String, ?> and records of those)");
    }

    private static String toXml(Model model) {
        try {
            StringWriter w = new StringWriter();
            new MavenXpp3Writer().write(w, model);
            return w.toString();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Model fromXml(String xml) {
        try {
            return new MavenXpp3Reader().read(new StringReader(xml));
        } catch (Exception e) {
            throw new IllegalStateException("invalid stored model", e);
        }
    }
}
