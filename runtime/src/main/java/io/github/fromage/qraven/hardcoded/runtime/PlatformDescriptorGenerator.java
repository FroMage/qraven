package io.github.fromage.qraven.hardcoded.runtime;

import io.quarkus.bootstrap.BootstrapConstants;
import io.quarkus.maven.dependency.ArtifactCoords;
import io.quarkus.maven.dependency.ArtifactKey;
import io.quarkus.registry.CatalogMergeUtility;
import io.quarkus.registry.catalog.Category;
import io.quarkus.registry.catalog.Extension;
import io.quarkus.registry.catalog.ExtensionCatalog;
import io.quarkus.registry.catalog.ExtensionOrigin;
import io.quarkus.util.GlobUtil;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.maven.model.Model;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;

/**
 * quarkus-platform-bom-maven-plugin:generate-platform-descriptor, ported from the plugin's
 * {@code GeneratePlatformDescriptorJsonMojo} (resolving from the local repository rather than through Aether).
 *
 * <p>It reads the {@code dependencyManagement} of the installed BOM, turns the {@code META-INF/quarkus-extension.yaml}
 * of each extension it lists into an entry of the platform's extension catalog, applies the overrides and writes
 * the catalog as the {@code <artifactId>-<version>-<version>.json} artifact of the project.
 *
 * <p>Not supported: {@code platformRelease} and {@code extensionDependencyCheck}.
 */
public final class PlatformDescriptorGenerator {

    /** A Maven artifact as it appears in a BOM. */
    private record Coords(String groupId, String artifactId, String classifier, String extension, String version) {
        ArtifactKey key() {
            return ArtifactKey.of(groupId, artifactId, classifier, extension);
        }

        @Override
        public String toString() {
            return groupId + ":" + artifactId + ":" + classifier + ":" + extension + ":" + version;
        }
    }

    private record Overrides(Map<String, Extension> extensions, ExtensionCatalog rest) {}

    private final Map<String, String> config;
    private final String groupId;
    private final String artifactId;
    private final String version;
    private final Path baseDir;
    private final Path targetDir;
    private final Path localRepo;

    public PlatformDescriptorGenerator(Map<String, String> config, String groupId, String artifactId, String version,
            Path baseDir, Path targetDir, Path localRepo) {
        this.config = config;
        this.groupId = groupId;
        this.artifactId = artifactId;
        this.version = version;
        this.baseDir = baseDir;
        this.targetDir = targetDir;
        this.localRepo = localRepo;
    }

    /** The file the descriptor is generated to, which is also the one that gets installed. */
    public Path outputFile() {
        String configured = config.get("outputFile");
        if (configured != null) {
            return Path.of(expand(configured));
        }
        return targetDir.resolve(artifactId + "-" + version + "-" + version + ".json");
    }

    /** Generates the descriptor, returning the file written. */
    public Path generate() {
        String quarkusCoreGroupId = config.getOrDefault("quarkusCoreGroupId", "io.quarkus");
        String quarkusCoreArtifactId = config.getOrDefault("quarkusCoreArtifactId", "quarkus-core");
        String bomGroupId = config.getOrDefault("bomGroupId", groupId);
        String bomArtifactId = config.getOrDefault("bomArtifactId", artifactId);
        String bomVersion = config.getOrDefault("bomVersion", version);
        String quarkusCoreVersion = config.get("quarkusCoreVersion");
        String upstreamQuarkusCoreVersion = config.get("upstreamQuarkusCoreVersion");
        boolean skipArtifactIdCheck = flag("skipArtifactIdCheck");
        boolean skipBomCheck = flag("skipBomCheck");
        boolean skipCategoryCheck = flag("skipCategoryCheck");
        Set<String> ignoredGroupIds = new HashSet<>(list("ignoredGroupIds"));
        Set<String> processGroupIds = new HashSet<>(list("processGroupIds"));

        Coords jsonArtifact = new Coords(groupId, artifactId, version, "json", version);
        if (!skipArtifactIdCheck) {
            String expectedArtifactId = bomArtifactId + BootstrapConstants.PLATFORM_DESCRIPTOR_ARTIFACT_ID_SUFFIX;
            if (!artifactId.equals(expectedArtifactId)) {
                throw fail("The project's artifactId " + artifactId + " is expected to be " + expectedArtifactId);
            }
            if (!groupId.equals(bomGroupId)) {
                throw fail("The project's groupId " + groupId
                        + " is expected to match the groupId of the BOM which is " + bomGroupId);
            }
            if (!version.equals(bomVersion)) {
                throw fail("The project's version " + version
                        + " is expected to match the version of the BOM which is " + bomVersion);
            }
        }

        Coords bomArtifact = new Coords(bomGroupId, bomArtifactId, "", "pom", bomVersion);
        System.err.println("[" + artifactId + "] Generating catalog of extensions for " + bomArtifact);
        List<Coords> deps = dependencyManagement(bomArtifact);
        if (deps.isEmpty()) {
            System.err.println("[" + artifactId + "] WARNING: BOM " + bomArtifact + " does not include any dependency");
            return null;
        }

        List<Overrides> allOverrides = new ArrayList<>();
        for (String s : list("metadataOverrideArtifacts")) {
            ArtifactCoords coords = ArtifactCoords.fromString(s);
            Path f = repoFile(new Coords(coords.getGroupId(), coords.getArtifactId(), coords.getClassifier(),
                    coords.getType(), coords.getVersion()));
            if (!Files.isRegularFile(f)) {
                throw fail("Failed to resolve metadata override artifact " + coords + ": " + f + " does not exist");
            }
            allOverrides.add(overrides(f));
        }
        String overridesFile = config.get("overridesFile");
        if (overridesFile == null) {
            overridesFile = baseDir.resolve("src/main/resources/extensions-overrides.json").toString();
        }
        for (String path : expand(overridesFile).split(",")) {
            Path f = Path.of(path.trim());
            if (Files.exists(f)) {
                allOverrides.add(overrides(f));
            }
        }

        ExtensionCatalog.Mutable platformJson = ExtensionCatalog.builder();
        platformJson.setId(jsonArtifact.groupId() + ":" + jsonArtifact.artifactId() + ":" + jsonArtifact.classifier()
                + ":" + jsonArtifact.extension() + ":" + jsonArtifact.version());
        platformJson.setBom(ArtifactCoords.pom(bomGroupId, bomArtifactId, bomVersion));
        platformJson.setPlatform(true);

        List<Coords> importedDescriptors = deps.stream()
                .filter(d -> d.artifactId().endsWith(BootstrapConstants.PLATFORM_DESCRIPTOR_ARTIFACT_ID_SUFFIX)
                        && d.extension().equals("json")
                        && !(d.artifactId().equals(jsonArtifact.artifactId())
                                && d.groupId().equals(jsonArtifact.groupId())))
                .collect(Collectors.toList());

        Map<ArtifactKey, Extension> inheritedExtensions = Map.of();
        if (!importedDescriptors.isEmpty()) {
            List<ExtensionCatalog> importedCatalogs = new ArrayList<>(importedDescriptors.size());
            try {
                for (Coords a : importedDescriptors) {
                    Path f = repoFile(a);
                    if (!Files.isRegularFile(f)) {
                        throw fail("Failed to resolve inherited platform descriptor " + a + ": " + f
                                + " does not exist");
                    }
                    importedCatalogs.add(ExtensionCatalog.fromFile(f));
                }
            } catch (IOException e) {
                throw fail("Failed to read an inherited platform descriptor", e);
            }
            ExtensionCatalog baseCatalog = CatalogMergeUtility.merge(importedCatalogs);
            List<ExtensionOrigin> derivedFrom = baseCatalog.getDerivedFrom();
            if (baseCatalog.getId() != null) {
                derivedFrom = new ArrayList<>(derivedFrom);
                ExtensionOrigin.Mutable origin = ExtensionOrigin.builder();
                origin.setId(baseCatalog.getId());
                origin.setPlatform(baseCatalog.isPlatform());
                origin.setBom(baseCatalog.getBom());
                derivedFrom.add(origin);
            }
            platformJson.setDerivedFrom(derivedFrom);
            baseCatalog.getCategories().forEach(c -> platformJson.addCategory(c.mutable()));

            Collection<Extension> extensions = baseCatalog.getExtensions();
            if (!extensions.isEmpty()) {
                inheritedExtensions = new HashMap<>(extensions.size());
                for (Extension e : extensions) {
                    inheritedExtensions.put(e.getArtifact().getKey(), e);
                }
            }
            platformJson.setMetadata(baseCatalog.getMetadata());
        }

        Set<ArtifactKey> ignoredKeys = new HashSet<>();
        List<Pattern> ignoredPatterns = new ArrayList<>();
        for (String coordsStr : list("ignoredArtifacts")) {
            if (coordsStr.contains("*")) {
                ignoredPatterns.add(Pattern.compile(GlobUtil.toRegexPattern(coordsStr)));
            } else {
                ignoredKeys.add(ArtifactKey.fromString(coordsStr));
            }
        }

        Set<String> referencedCategories = new HashSet<>();
        boolean jsonFoundInBom = false;
        for (Coords artifact : deps) {
            if (!skipBomCheck && !jsonFoundInBom) {
                jsonFoundInBom = artifact.equals(jsonArtifact);
            }

            // filtering non jar artifacts
            if (!artifact.extension().equals("jar")
                    || "javadoc".equals(artifact.classifier())
                    || "tests".equals(artifact.classifier())
                    || "sources".equals(artifact.classifier())
                    || artifact.artifactId().endsWith("-deployment")) {
                continue;
            }

            if (quarkusCoreVersion == null && artifact.artifactId().equals(quarkusCoreArtifactId)
                    && artifact.groupId().equals(quarkusCoreGroupId)) {
                quarkusCoreVersion = artifact.version();
            }

            if (processGroupIds.isEmpty()) {
                if (ignoredGroupIds.contains(artifact.groupId())) {
                    continue;
                }
            } else if (!processGroupIds.contains(artifact.groupId())) {
                continue;
            }

            if (ignoredKeys.contains(artifact.key())) {
                continue;
            }
            if (ignoredPatterns.stream().anyMatch(p -> p.matcher(artifact.toString()).matches())) {
                continue;
            }

            Extension inherited = inheritedExtensions.get(artifact.key());
            Extension.Mutable extension = inherited == null ? null : inherited.mutable();
            List<ExtensionOrigin> origins;
            if (extension == null) {
                Path jar = repoFile(artifact);
                if (!Files.isRegularFile(jar)) {
                    // there are some parent poms that appear as jars for some reason
                    continue;
                }
                try {
                    extension = processJar(artifact, jar, deps);
                } catch (IOException e) {
                    throw fail("Failed to process dependency " + artifact, e);
                }
                if (extension == null) {
                    continue;
                }
                origins = List.of(platformJson);
            } else {
                origins = new ArrayList<>(extension.getOrigins().size() + 1);
                origins.addAll(extension.getOrigins());
                origins.add(platformJson);
            }
            extension.setOrigins(origins);

            String key = extensionId(extension);
            for (Overrides o : allOverrides) {
                Extension extOverride = o.extensions().get(key);
                if (extOverride != null) {
                    extension = mergeObject(extension, extOverride);
                }
            }
            platformJson.addExtension(extension);

            if (!skipCategoryCheck) {
                try {
                    @SuppressWarnings("unchecked")
                    Collection<String> extCategories = (Collection<String>) extension.getMetadata().get("categories");
                    if (extCategories != null) {
                        referencedCategories.addAll(extCategories);
                    }
                } catch (ClassCastException e) {
                    System.err.println("[" + artifactId
                            + "] WARNING: Failed to cast the extension categories list to java.util.Collection<String>");
                }
            }
        }

        if (!skipBomCheck && !jsonFoundInBom) {
            throw fail("Failed to locate " + jsonArtifact + " in the dependencyManagement section of " + bomArtifact);
        }
        if (quarkusCoreVersion == null) {
            throw fail("Failed to determine the Quarkus Core version for " + bomArtifact);
        }
        platformJson.setQuarkusCoreVersion(quarkusCoreVersion);
        if (upstreamQuarkusCoreVersion != null && !upstreamQuarkusCoreVersion.isBlank()) {
            platformJson.setUpstreamQuarkusCoreVersion(upstreamQuarkusCoreVersion);
        }

        for (Overrides o : allOverrides) {
            if (o.rest() != null) {
                applyCategoryOverrides(platformJson, o.rest().getCategories());
                if (!o.rest().getMetadata().isEmpty()) {
                    if (platformJson.getMetadata().isEmpty()) {
                        platformJson.setMetadata(o.rest().getMetadata());
                    } else {
                        platformJson.getMetadata().putAll(o.rest().getMetadata());
                    }
                }
            }
        }

        addReleaseInfo(platformJson);
        if (!skipCategoryCheck) {
            validateCategories(platformJson, referencedCategories);
        }

        Path outputFile = outputFile();
        try {
            Files.createDirectories(outputFile.getParent());
            Files.deleteIfExists(outputFile);
            platformJson.build().persist(outputFile);
        } catch (IOException e) {
            throw fail("Failed to persist the platform descriptor", e);
        }
        System.err.println("[" + artifactId + "] Extensions file written to " + outputFile);
        return outputFile;
    }

    // ------------------------------------------------------------------------------------------ BOM

    /** The dependencyManagement of the installed BOM, which qraven has flattened so it needs no parent or imports. */
    private List<Coords> dependencyManagement(Coords bom) {
        Path pom = repoFile(bom);
        if (!Files.isRegularFile(pom)) {
            throw fail("Failed to resolve " + bom + ": " + pom + " does not exist, was the BOM built?");
        }
        Model model;
        try {
            try (var in = Files.newInputStream(pom)) {
                model = new MavenXpp3Reader().read(in);
            }
        } catch (IOException | org.codehaus.plexus.util.xml.pull.XmlPullParserException e) {
            throw fail("Failed to parse " + pom, e);
        }
        if (model.getParent() != null) {
            System.err.println("[" + artifactId + "] WARNING: " + pom
                    + " has a parent, dependency constraints from the parent hierarchy will be ignored");
        }
        if (model.getDependencyManagement() == null) {
            return List.of();
        }
        Properties props = model.getProperties();
        props.setProperty("project.groupId", bom.groupId());
        props.setProperty("project.artifactId", model.getArtifactId());
        props.setProperty("project.version", bom.version());
        List<Coords> deps = new ArrayList<>();
        for (var d : model.getDependencyManagement().getDependencies()) {
            deps.add(new Coords(resolveProperties(d.getGroupId(), props), resolveProperties(d.getArtifactId(), props),
                    nullToEmpty(resolveProperties(d.getClassifier(), props)),
                    resolveProperties(d.getType(), props), resolveProperties(d.getVersion(), props)));
        }
        return deps;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String resolveProperties(String value, Properties props) {
        if (value == null || !value.contains("${")) {
            return value;
        }
        StringBuilder sb = new StringBuilder();
        int offset = 0;
        while (offset < value.length()) {
            int start = value.indexOf("${", offset);
            int end = start < 0 ? -1 : value.indexOf('}', start);
            if (end < 0) {
                break;
            }
            String propValue = props.getProperty(value.substring(start + 2, end));
            sb.append(value, offset, start);
            sb.append(propValue != null ? propValue : value.substring(start, end + 1));
            offset = end + 1;
        }
        return sb.append(value, offset, value.length()).toString();
    }

    private Path repoFile(Coords c) {
        String name = c.artifactId() + "-" + c.version() + (c.classifier().isEmpty() ? "" : "-" + c.classifier())
                + "." + c.extension();
        return localRepo.resolve(c.groupId().replace('.', '/')).resolve(c.artifactId()).resolve(c.version())
                .resolve(name);
    }

    // ------------------------------------------------------------------------------------------ extensions

    private Extension.Mutable processJar(Coords artifact, Path jar, List<Coords> bomDependencies) throws IOException {
        try (FileSystem fs = FileSystems.newFileSystem(jar)) {
            Path metaInf = fs.getPath(BootstrapConstants.META_INF);
            if (!Files.exists(metaInf)) {
                return null;
            }
            Path yaml = metaInf.resolve(BootstrapConstants.QUARKUS_EXTENSION_FILE_NAME);
            if (Files.exists(yaml)) {
                Extension.Mutable extension = transformLegacyToNew(Extension.mutableFromFile(yaml));
                resolveIntegratesVersions(extension, bomDependencies);
                if (extension.getArtifact() == null) {
                    throw fail(yaml + " of " + artifact
                            + " is missing the artifact coordinates, please make sure the extension metadata is complete");
                }
                return extension;
            }
            if (Files.exists(metaInf.resolve(BootstrapConstants.DESCRIPTOR_FILE_NAME))) {
                Extension.Mutable e = Extension.builder();
                e.setArtifact(ArtifactCoords.of(artifact.groupId(), artifact.artifactId(), artifact.classifier(),
                        artifact.extension(), artifact.version()));
                e.setName(artifact.artifactId());
                return e;
            }
            return null;
        }
    }

    private static String extensionId(Extension e) {
        return e.getArtifact().getGroupId() + ":" + e.getArtifact().getArtifactId();
    }

    private Overrides overrides(Path file) {
        if (!Files.isRegularFile(file)) {
            throw fail(file + " is not a file");
        }
        System.err.println("[" + artifactId + "] Loading overrides file " + file);
        try {
            ExtensionCatalog catalog = ExtensionCatalog.fromFile(file);
            Map<String, Extension> extensions = new HashMap<>();
            for (Extension e : catalog.getExtensions()) {
                extensions.put(extensionId(e), e);
            }
            return new Overrides(extensions, catalog);
        } catch (IOException e) {
            throw fail("Failed to read " + file, e);
        }
    }

    private static Extension.Mutable mergeObject(Extension.Mutable extObject, Extension extOverride) {
        ArtifactCoords overrideCoords = extOverride.getArtifact();
        if (overrideCoords != null) {
            if (overrideCoords.getGroupId() != null && overrideCoords.getArtifactId() != null
                    && overrideCoords.getVersion() != null) {
                extObject.setArtifact(overrideCoords);
            } else {
                ArtifactCoords originalCoords = extObject.getArtifact();
                extObject.setArtifact(ArtifactCoords.of(
                        overrideCoords.getGroupId() == null ? originalCoords.getGroupId() : overrideCoords.getGroupId(),
                        overrideCoords.getArtifactId() == null ? originalCoords.getArtifactId()
                                : overrideCoords.getArtifactId(),
                        overrideCoords.getClassifier(),
                        overrideCoords.getType() == null ? originalCoords.getType() : overrideCoords.getType(),
                        overrideCoords.getVersion() == null ? originalCoords.getVersion()
                                : overrideCoords.getVersion()));
            }
        }
        if (!extOverride.getMetadata().isEmpty()) {
            if (extObject.getMetadata().isEmpty()) {
                extObject.setMetadata(extOverride.getMetadata());
            } else {
                extObject.getMetadata().putAll(extOverride.getMetadata());
            }
        }
        if (extOverride.getName() != null) {
            extObject.setName(extOverride.getName());
        }
        if (!extOverride.getOrigins().isEmpty()) {
            extObject.setOrigins(extOverride.getOrigins());
        }
        return extObject;
    }

    private static Extension.Mutable transformLegacyToNew(Extension.Mutable extObject) {
        Map<String, Object> metadata = extObject.getMetadata();
        Object labels = metadata.get("labels");
        if (labels != null) {
            metadata.put("keywords", labels);
            metadata.remove("labels");
        }
        return extObject;
    }

    @SuppressWarnings("unchecked")
    private void resolveIntegratesVersions(Extension.Mutable extObject, List<Coords> bomDependencies) {
        Object integratesObj = extObject.getMetadata().get("integrates");
        if (integratesObj == null) {
            return;
        }
        if (!(integratesObj instanceof List)) {
            throw fail("Extension " + extObject.getArtifact() + " has invalid 'integrates' metadata: expected a List but got "
                    + integratesObj.getClass().getName());
        }
        List<Map<String, String>> integratesList = (List<Map<String, String>>) integratesObj;
        for (int i = 0; i < integratesList.size(); i++) {
            Map<String, String> integrates = integratesList.get(i);
            String name = integrates.get("name");
            String artifact = integrates.get("artifact");
            String integratedVersion = integrates.get("version");
            String where = "Extension " + extObject.getArtifact() + " has 'integrates' entry at index " + i;
            if (name == null || name.isEmpty()) {
                throw fail(where + " missing mandatory 'name' field");
            }
            if (artifact == null || artifact.isEmpty()) {
                throw fail(where + " (name: '" + name + "') missing mandatory 'artifact' field");
            }
            if (integratedVersion == null || integratedVersion.isEmpty()) {
                throw fail(where + " (name: '" + name + "') missing mandatory 'version' field");
            }
            String[] parts = artifact.split(":");
            if (parts.length != 2) {
                throw fail(where + " '" + name + "' with invalid artifact format: '" + artifact
                        + "'. Expected format: 'groupId:artifactId'");
            }
            for (Coords dep : bomDependencies) {
                if (dep.groupId().equals(parts[0]) && dep.artifactId().equals(parts[1])) {
                    if (!integratedVersion.equals(dep.version())) {
                        System.err.println("[" + artifactId + "] Upgrading " + name + " " + integratedVersion + " -> "
                                + dep.version() + " in " + extObject.getArtifact()
                                + "'s extension metadata to match the version of " + artifact + " in Platform BOMs");
                        integrates.put("version", dep.version());
                    }
                    break;
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------ categories

    private void addReleaseInfo(ExtensionCatalog.Mutable platformJson) {
        if (!flag("generateReleaseInfo")) {
            return;
        }
        String bomVersion = platformJson.getBom().getVersion();
        int dot = bomVersion.indexOf('.');
        if (dot > 0) {
            int nextDot = bomVersion.indexOf('.', dot + 1);
            if (nextDot > 0) {
                dot = nextDot;
            }
        }
        Map<String, Object> release = new java.util.LinkedHashMap<>();
        release.put("platformKey", platformJson.getBom().getGroupId());
        release.put("stream", dot <= 0 ? bomVersion : bomVersion.substring(0, dot));
        release.put("version", bomVersion);
        release.put("members", List.of(platformJson.getId()));
        platformJson.getMetadata().put("platform-release", release);
    }

    private static void applyCategoryOverrides(ExtensionCatalog.Mutable platformJson, List<Category> overrides) {
        if (overrides.isEmpty()) {
            return;
        }
        List<Category> categories = new ArrayList<>(platformJson.getCategories());
        for (Category c : overrides) {
            int i = -1;
            for (int j = 0; j < categories.size() && i < 0; ++j) {
                if (categories.get(j).getId().equals(c.getId())) {
                    i = j;
                }
            }
            if (i < 0) {
                categories.add(c.mutable());
                continue;
            }
            Category.Mutable jsonC = categories.get(i).mutable();
            if (c.getDescription() != null) {
                jsonC.setDescription(c.getDescription());
            }
            if (!c.getMetadata().isEmpty()) {
                Map<String, Object> metadata = new HashMap<>(jsonC.getMetadata());
                metadata.putAll(c.getMetadata());
                jsonC.setMetadata(metadata);
            }
            if (c.getName() != null) {
                jsonC.setName(c.getName());
            }
            categories.set(i, jsonC);
        }
        platformJson.setCategories(categories);
    }

    private void validateCategories(ExtensionCatalog.Mutable platformJson, Set<String> referencedCategories) {
        Set<String> catalogCategories = platformJson.getCategories().stream().map(Category::getId)
                .collect(Collectors.toSet());
        List<String> missing = referencedCategories.stream().filter(c -> !catalogCategories.contains(c)).sorted()
                .collect(Collectors.toList());
        if (!missing.isEmpty()) {
            throw fail("The following categories referenced from extensions are missing from the generated catalog: "
                    + String.join(", ", missing));
        }
    }

    // ------------------------------------------------------------------------------------------ config

    private boolean flag(String name) {
        String v = config.get(name);
        if (v == null) {
            return false;
        }
        if (v.startsWith("${") && v.endsWith("}")) {
            String prop = System.getProperty(v.substring(2, v.length() - 1));
            return prop != null && !"false".equalsIgnoreCase(prop);
        }
        return Boolean.parseBoolean(v);
    }

    private List<String> list(String name) {
        String v = config.get(name);
        if (v == null || v.isBlank()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (String s : v.split(",")) {
            if (!s.isBlank()) {
                values.add(s.trim());
            }
        }
        return values;
    }

    private String expand(String value) {
        return value
                .replace("${project.build.directory}", targetDir.toString())
                .replace("${project.basedir}", baseDir.toString())
                .replace("${basedir}", baseDir.toString());
    }

    private RuntimeException fail(String message) {
        return new RuntimeException("[" + artifactId + "] " + message);
    }

    private RuntimeException fail(String message, Throwable cause) {
        return new RuntimeException("[" + artifactId + "] " + message, cause);
    }
}
