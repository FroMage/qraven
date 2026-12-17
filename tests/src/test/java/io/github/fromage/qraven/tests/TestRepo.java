package io.github.fromage.qraven.tests;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Cleanup of what the end-to-end tests install in the real {@code ~/.m2/repository}, under {@code com/test}. Only the
 * named directories are removed, so the rest of the local repository (which the tests depend on, and which is slow to
 * repopulate) is left alone.
 */
final class TestRepo {

    private TestRepo() {
    }

    /** Deletes the given directories, relative to {@code ~/.m2/repository/com/test}, if they exist. */
    static void removeInstalled(String... relativeDirs) throws IOException {
        Path base = Path.of(System.getProperty("user.home"), ".m2/repository/com/test");
        for (String dir : relativeDirs) {
            Path installed = base.resolve(dir).normalize();
            if (!installed.startsWith(base) || installed.equals(base) || !Files.isDirectory(installed)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(installed)) {
                for (Path p : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                    Files.delete(p);
                }
            }
        }
    }
}
