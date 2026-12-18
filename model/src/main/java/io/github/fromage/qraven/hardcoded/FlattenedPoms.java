package io.github.fromage.qraven.hardcoded;

import java.nio.file.Path;

/**
 * Where generation writes the flattened pom of a platform BOM and where the build reads it back. Both go through
 * here so that they cannot disagree: {@code <groupId>/<artifactId>-<version>.pom} under the {@code flattened-poms}
 * directory, so that two modules with the same artifactId and version in different groups do not share a file.
 */
public final class FlattenedPoms {

    /** The directory next to the generation state that holds the flattened poms. */
    public static final String DIRECTORY = "flattened-poms";

    private FlattenedPoms() {
    }

    /** The file of the module's flattened pom in {@code flattenedPomsDir}. */
    public static Path file(Path flattenedPomsDir, String groupId, String artifactId, String version) {
        return flattenedPomsDir.resolve(groupId).resolve(artifactId + "-" + version + ".pom");
    }
}
