package io.github.fromage.qraven.tests;

import java.io.IOException;
import java.io.OutputStream;
import javax.tools.ToolProvider;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Cleanup of what the end-to-end tests install under {@code com/test} of the local repository, which is the private one of
 * {@link TestEnv} (never the real {@code ~/.m2/repository}). It keeps one test class from seeing what an earlier one
 * installed. Only the named directories are removed, so the rest of the local repository is left alone.
 */
final class TestRepo {

    private TestRepo() {
    }

    /** Deletes the given directories, relative to {@code <user.home>/.m2/repository/com/test}, if they exist. */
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

    /**
     * Puts stand-ins for the Maven plugin API, built from the stubs of {@code src/test/resources/plugin-descriptor}, in
     * the private local repository under the coordinates of the real artifacts, so that a test that needs them does
     * not download anything. Call {@link #restore} for the same directories once done: the real artifacts, linked
     * from the repository the build runs with, come back.
     */
    static void installPluginApiStubs(Path scratch) throws IOException {
        Path sources = Path.of(System.getProperty("user.dir"), "src/test/resources/plugin-descriptor/stubs");
        Path classes = Files.createDirectories(scratch.resolve("plugin-api-stub-classes"));
        List<String> files;
        try (Stream<Path> walk = Files.walk(sources)) {
            files = walk.filter(p -> p.toString().endsWith(".java")).map(Path::toString).toList();
        }
        List<String> args = new java.util.ArrayList<>(List.of("-d", classes.toString(), "--release", "17"));
        args.addAll(files);
        if (ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)) != 0) {
            throw new IOException("Cannot compile the plugin API stubs");
        }
        installStub(classes, "org/apache/maven", "maven-plugin-api", "3.9.6",
                "org/apache/maven/plugin/", "org/apache/maven/project/");
        installStub(classes, "org/apache/maven/plugin-tools", "maven-plugin-annotations", "3.8.1",
                "org/apache/maven/plugins/annotations/");
    }

    /** Puts back, from the repository the build runs with, what {@link #installPluginApiStubs} replaced. */
    static void restorePluginApi() throws IOException {
        restore("org/apache/maven/maven-plugin-api/3.9.6");
        restore("org/apache/maven/plugin-tools/maven-plugin-annotations/3.8.1");
    }

    private static void installStub(Path classes, String groupPath, String artifactId, String version,
            String... prefixes) throws IOException {
        Path dir = TestEnv.repo().resolve(groupPath).resolve(artifactId).resolve(version);
        deleteTree(dir); // unlinks what is linked from the source repository, which is never written to
        Files.createDirectories(dir);
        Path jar = dir.resolve(artifactId + "-" + version + ".jar");
        try (OutputStream out = Files.newOutputStream(jar); JarOutputStream jos = new JarOutputStream(out);
                Stream<Path> walk = Files.walk(classes)) {
            for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile).sorted()::iterator) {
                String name = classes.relativize(p).toString().replace('\\', '/');
                if (List.of(prefixes).stream().anyMatch(name::startsWith)) {
                    jos.putNextEntry(new JarEntry(name));
                    Files.copy(p, jos);
                    jos.closeEntry();
                }
            }
        }
        Files.writeString(dir.resolve(artifactId + "-" + version + ".pom"), "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">"
                + "<modelVersion>4.0.0</modelVersion><groupId>" + groupPath.replace('/', '.') + "</groupId><artifactId>"
                + artifactId + "</artifactId><version>" + version + "</version></project>");
    }

    private static void restore(String relativeDir) throws IOException {
        Path dir = TestEnv.repo().resolve(relativeDir);
        deleteTree(dir);
        Path source = TestEnv.SOURCE_REPO.resolve(relativeDir);
        if (Files.isDirectory(source)) {
            try (Stream<Path> walk = Files.walk(source)) {
                for (Path p : (Iterable<Path>) walk::iterator) {
                    Path target = dir.resolve(source.relativize(p).toString());
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(target);
                    } else {
                        Files.createLink(target, p);
                    }
                }
            }
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (Files.isDirectory(dir)) {
            try (Stream<Path> walk = Files.walk(dir)) {
                for (Path p : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                    Files.delete(p);
                }
            }
        }
    }
}
