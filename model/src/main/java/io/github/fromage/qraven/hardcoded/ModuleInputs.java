package io.github.fromage.qraven.hardcoded;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

/**
 * The files a module's installed artifact is built from, and the timestamp test that says whether any of them
 * changed since it was installed. The incremental build and the check for stale bootstrap jars both use it, so that
 * a module is stale for the bootstrap build exactly when the incremental build would rebuild it.
 *
 * @param resourceDirs the resource directories, absolute or relative to {@code baseDir}
 * @param jarInputs the directories packaged into the extra classifier jars
 */
public record ModuleInputs(Path baseDir, Path pomFile, boolean kotlin, boolean testJava, boolean testKotlin,
        boolean protobuf, boolean testProtobuf, boolean antlr, List<String> resourceDirs, List<Path> jarInputs) {

    /** Why the module has to be rebuilt given the modification time of its installed artifact, or null if nothing is newer. */
    public String changedSince(long artifactMtime) {
        for (Path input : jarInputs) {
            if (newer(input, artifactMtime)) return "jar inputs newer";
        }
        if (newer(baseDir.resolve("src/main/java"), artifactMtime)) return "sources newer";
        if (kotlin && newer(baseDir.resolve("src/main/kotlin"), artifactMtime)) return "kotlin sources newer";
        for (String dir : resourceDirs) {
            if (newer(baseDir.resolve(dir), artifactMtime)) return "resources newer in " + dir;
        }
        if (protobuf && newer(baseDir.resolve("src/main/proto"), artifactMtime)) return "protobuf sources newer";
        if (antlr && newer(baseDir.resolve("src/main/antlr4"), artifactMtime)) return "antlr sources newer";
        if (testJava && newer(baseDir.resolve("src/test/java"), artifactMtime)) return "test sources newer";
        if (testKotlin && newer(baseDir.resolve("src/test/kotlin"), artifactMtime)) return "test kotlin sources newer";
        if (testProtobuf && newer(baseDir.resolve("src/test/proto"), artifactMtime)) return "test protobuf sources newer";
        try {
            if (Files.getLastModifiedTime(pomFile).toMillis() > artifactMtime) return "pom newer";
        } catch (IOException e) {
            return "unreadable: " + e;
        }
        return null;
    }

    /** Whether a directory, or anything under it (directories count: they change when a file is added or removed), is newer. */
    private static boolean newer(Path dir, long mtime) {
        if (!Files.isDirectory(dir)) return false;
        try (var stream = Files.walk(dir)) {
            return stream.anyMatch((Predicate<Path>) p -> {
                try {
                    return Files.getLastModifiedTime(p).toMillis() > mtime;
                } catch (IOException e) {
                    return true; // unreadable: treat as changed (fail safe)
                }
            });
        } catch (IOException e) {
            return true;
        }
    }
}
