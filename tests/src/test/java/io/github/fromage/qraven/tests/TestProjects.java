package io.github.fromage.qraven.tests;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * The projects of {@code test-projects/}. They are fixtures: a test that builds one, or edits its sources, does it
 * in its own copy, so that no test leaves anything (a {@code target/}, a modification time) for another one, whatever
 * the order they run in.
 */
final class TestProjects {

    /** {@code test-projects/} of the repository. */
    static final Path ROOT = Path.of(System.getProperty("user.dir")).getParent().resolve("test-projects");

    private TestProjects() {
    }

    /** A copy of the project, without what an earlier build left in it, as {@code into/<name>}. */
    static Path copy(String name, Path into) throws IOException {
        Path fixture = ROOT.resolve(name);
        Path project = into.resolve(name);
        try (Stream<Path> paths = Files.walk(fixture)) {
            for (Path source : paths.toList()) {
                Path relative = fixture.relativize(source);
                if (relative.getNameCount() > 0 && containsTarget(relative)) {
                    continue;
                }
                Path target = project.resolve(relative.toString());
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target);
                }
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        return project;
    }

    private static boolean containsTarget(Path relative) {
        for (Path part : relative) {
            if (part.toString().equals("target")) {
                return true;
            }
        }
        return false;
    }
}
