package io.github.fromage.qraven.tests;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * The hermetic environment of the whole test JVM (issue #70): a private {@code user.home}, with a private local
 * repository in it, so that no test reads or writes the real {@code ~/.m2}, whatever else runs on the machine.
 * <p>
 * {@link #init()} runs before any test class is loaded (see {@link TestEnvListener}). It
 * <ul>
 * <li>creates {@code <target>/test-home}, emptied first, and sets {@code user.home} to it;</li>
 * <li>fills {@code test-home/.m2/repository} with hard links to the files of the repository the build runs with
 * (so that the dependencies the tests resolve do not come from the network), except {@code com/test}, where the tests
 * install what they build, which therefore starts empty and is never shared with the real repository, and
 * {@code io/github/fromage/qraven} (qraven itself, which other builds on the machine install over), which is copied;</li>
 * <li>clears {@code maven.repo.local} so that the private repository is the local repository, as it is for a user
 * who gave no flag.</li>
 * </ul>
 * The JVMs the tests start must be given {@link #HOME_ARG}, which hands them the same home.
 */
final class TestEnv {

    /** The repository the dependencies come from; read, never installed into. */
    static final Path SOURCE_REPO;
    /** The private {@code user.home}. */
    static final Path HOME;

    static {
        String source = System.getProperty("qraven.test.sourceRepo");
        if (source == null || source.isBlank()) {
            source = System.getProperty("maven.repo.local");
        }
        Path repo = source == null || source.isBlank()
                ? Path.of(System.getProperty("user.home"), ".m2", "repository")
                : Path.of(source);
        SOURCE_REPO = repo.toAbsolutePath().normalize();
        String base = System.getProperty("qraven.test.home");
        HOME = (base == null || base.isBlank()
                ? Path.of(System.getProperty("user.dir"), "target", "test-home")
                : Path.of(base)).toAbsolutePath().normalize();
    }

    private static boolean initialized;

    private TestEnv() {
    }

    /** Idempotent: the launcher may open several sessions in one JVM. */
    static synchronized void init() {
        if (initialized) {
            return;
        }
        initialized = true;
        try {
            if (Files.exists(HOME)) {
                deleteTree(HOME);
            }
            Path repo = Files.createDirectories(HOME.resolve(".m2/repository"));
            if (Files.isDirectory(SOURCE_REPO) && !SOURCE_REPO.startsWith(HOME)) {
                linkTree(SOURCE_REPO, repo);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot set up the hermetic test home " + HOME, e);
        }
        System.setProperty("user.home", HOME.toString());
        System.clearProperty("maven.repo.local");
    }

    /** The private local repository. */
    static Path repo() {
        return HOME.resolve(".m2/repository");
    }

    /** The argument that gives a JVM started by a test the same private home, and so repository, as the test JVM. */
    static final String HOME_ARG = "-Duser.home=" + HOME;

    private static void linkTree(Path from, Path to) throws IOException {
        Path excluded = from.resolve("com/test");
        Path own = to.resolve("io/github/fromage/qraven");
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (dir.equals(excluded)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Files.createDirectories(to.resolve(from.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path target = to.resolve(from.relativize(file).toString());
                if (target.startsWith(own)) {
                    // qraven itself is copied: other builds on the machine install over it while the tests run
                    Files.copy(file, target);
                    return FileVisitResult.CONTINUE;
                }
                try {
                    Files.createLink(target, file);
                } catch (IOException | UnsupportedOperationException e) {
                    // another file system than the source repository's: a link that reads through
                    Files.createSymbolicLink(target, file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void deleteTree(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(p);
            }
        }
    }
}
