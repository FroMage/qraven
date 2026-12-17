package io.github.fromage.qraven.hardcoded;

import java.nio.file.Path;
import java.util.Objects;

/**
 * The local Maven repository: {@code ~/.m2/repository} unless {@code -Dmaven.repo.local=<dir>} says otherwise, the
 * same flag, with the same meaning, as in Maven. Every place that reads from or installs to the local repository goes
 * through here.
 * <p>
 * The property is a system property, which the CLI and the generated build both set from {@code -D} before anything
 * else, and the answer is cached until it changes. {@code settings.xml}'s {@code localRepository} is not read.
 */
public final class LocalRepository {

    public static final String PROPERTY = "maven.repo.local";

    /** Stands for the local repository in the paths of the build, like {@code $HOME} stands for the home directory. */
    public static final String TOKEN = "$M2";

    /** The repository for one value of the properties it comes from. */
    private record Resolved(String property, String home, Path path, String prefix) {
    }

    private static volatile Resolved cached = of(System.getProperty(PROPERTY), System.getProperty("user.home"));

    private LocalRepository() {
    }

    private static Resolved of(String property, String home) {
        Path path = compute(property, home);
        return new Resolved(property, home, path, path + "/");
    }

    /**
     * The properties are two lookups, and the answer is only recomputed when they changed (which only a test, or a
     * {@code -D} given after first use, does), so this is as cheap as a constant on the hot paths.
     */
    private static Resolved current() {
        Resolved r = cached;
        String property = System.getProperty(PROPERTY);
        String home = System.getProperty("user.home");
        if (!Objects.equals(r.property, property) || !Objects.equals(r.home, home)) {
            r = of(property, home);
            cached = r;
        }
        return r;
    }

    /** The absolute, normalized directory of the local repository. */
    public static Path path() {
        return current().path;
    }

    /** {@link #path()} with a trailing slash, for prefix tests on the path strings of classpath entries. */
    public static String prefix() {
        return current().prefix;
    }

    public static Path compute(String property, String home) {
        if (property == null || property.isBlank()) {
            return Path.of(home, ".m2", "repository");
        }
        String p = property.trim();
        if (p.equals("~")) {
            p = home;
        } else if (p.startsWith("~/")) {
            p = home + p.substring(1);
        }
        return Path.of(p).toAbsolutePath().normalize();
    }

    /** A path below the local repository with {@link #TOKEN} in place of the repository, others unchanged. */
    public static String portable(String path) {
        String prefix = prefix();
        return path.startsWith(prefix) ? TOKEN + "/" + path.substring(prefix.length()) : path;
    }

    /** The reverse of {@link #portable(String)}. */
    public static String resolve(String path) {
        return path.startsWith("$M2/") ? prefix() + path.substring(4) : path;
    }
}
