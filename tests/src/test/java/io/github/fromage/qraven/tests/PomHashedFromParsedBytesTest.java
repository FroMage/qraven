package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.PomParser;
import io.github.fromage.qraven.hardcoded.StateStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The hash recorded for an input pom (what the incremental generation compares) is the hash of the bytes the model
 * builder parsed, not of the file as it is when the hash is taken later.
 */
class PomHashedFromParsedBytesTest {

    private static final String VERSION = "1.2.3";
    private static final String KEY = "environment-1";

    private static String root() {
        return """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.test</groupId><artifactId>parent</artifactId><version>1.0</version>
                  <packaging>pom</packaging>
                  <modules><module>a</module><module>b</module><module>c</module></modules>
                </project>
                """;
    }

    private static String child(String artifactId, String... dependencies) {
        StringBuilder deps = new StringBuilder();
        for (String d : dependencies) {
            deps.append("<dependency><groupId>com.test</groupId><artifactId>").append(d)
                    .append("</artifactId><version>1.0</version></dependency>");
        }
        return """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>com.test</groupId><artifactId>parent</artifactId><version>1.0</version></parent>
                  <artifactId>%s</artifactId>
                  <dependencies>%s</dependencies>
                </project>
                """.formatted(artifactId, deps);
    }

    private static Path project(Path dir) throws Exception {
        Path root = dir.toAbsolutePath();
        Files.createDirectories(root);
        Files.writeString(root.resolve("pom.xml"), root());
        for (String n : List.of("a", "b", "c")) {
            Files.createDirectories(root.resolve(n));
            Files.writeString(root.resolve(n).resolve("pom.xml"), child(n));
        }
        return root;
    }

    /** What the hash of a pom has always been: the first 16 bytes of the SHA-256 of its bytes, in hex. */
    private static String oldHash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes), 0, 16);
    }

    private static StateStore.State state(Path dir, List<ModuleInfo> modules) throws Exception {
        Path file = dir.resolve("state-" + System.nanoTime() + ".cbor");
        StateStore.write(file, VERSION, dir, KEY, modules);
        return StateStore.read(file, VERSION, dir, KEY).orElseThrow();
    }

    private static ModuleInfo module(List<ModuleInfo> modules, String artifactId) {
        return modules.stream().filter(m -> m.getArtifactId().equals(artifactId)).findFirst().orElseThrow();
    }

    @Test
    void aPomEditedAfterItsModelWasBuiltIsStillSeenAsChangedByTheNextIncrementalRun(@TempDir Path dir)
            throws Exception {
        Path root = project(dir.resolve("p"));
        Path bPom = root.resolve("b/pom.xml");
        // the user's edit lands after the model of b was built, and before the pom is hashed: b depends on a
        PomParser parser = new PomParser(root, new DependencyResolver());
        AtomicInteger hookCalls = new AtomicInteger();
        parser.setModelBuiltHook(pom -> {
            if (pom.toAbsolutePath().equals(bPom) && hookCalls.incrementAndGet() == 1) {
                try {
                    Files.writeString(bPom, child("b", "a"));
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
            }
        });
        List<ModuleInfo> first = parser.parseProject();
        assertThat(hookCalls.get()).isEqualTo(1);
        assertThat(module(first, "b").getReactorDependencies()).as("the model is that of the pom before the edit")
                .doesNotContain("com.test:a");

        // the next run must see that the pom is not what the model was built from
        PomParser.IncrementalResult second = new PomParser(root, new DependencyResolver())
                .parseIncremental(state(root, first));

        assertThat(second.usable()).isTrue();
        assertThat(second.recomputed()).as("b changed since its model was built").containsExactly("com.test:b");
        assertThat(module(second.modules(), "b").getReactorDependencies()).contains("com.test:a");

        // and once the model is rebuilt from the edited pom, nothing is stale any more
        PomParser.IncrementalResult third = new PomParser(root, new DependencyResolver())
                .parseIncremental(state(root, second.modules()));
        assertThat(third.usable()).isTrue();
        assertThat(third.recomputed()).isEmpty();
    }

    @Test
    void hashesAreTheOnesOfTheBytesTheBuilderParsedEvenForAParentReadThroughRelativePath(@TempDir Path dir)
            throws Exception {
        Path root = project(dir.resolve("p"));
        Path rootPom = root.resolve("pom.xml");
        byte[] rootBytes = Files.readAllBytes(rootPom);
        byte[] aBytes = Files.readAllBytes(root.resolve("a/pom.xml"));
        PomParser parser = new PomParser(root, new DependencyResolver());
        parser.setThreads(1);
        parser.setModelBuiltHook(pom -> {
            if (!pom.getParent().getFileName().toString().equals("a")) {
                return;
            }
            try {
                // changes the parent (read once through relativePath) and the module, after they were parsed
                Files.writeString(rootPom, root() + "<!-- edited -->");
                Files.writeString(pom, child(pom.getParent().getFileName().toString(), "c"));
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        });

        List<ModuleInfo> modules = parser.parseProject();

        Map<String, String> hashesOfA = module(modules, "a").getInputPomHashes();
        assertThat(hashesOfA).containsEntry(rootPom.toString(), oldHash(rootBytes));
        assertThat(hashesOfA).containsEntry(root.resolve("a/pom.xml").toString(), oldHash(aBytes));
        assertThat(hashesOfA).hasSize(2);
        assertThat(hashesOfA.get(rootPom.toString())).isNotEqualTo(oldHash(Files.readAllBytes(rootPom)));
    }

    @Test
    void hashesOfUnchangedPomsAreTheSameAsBefore(@TempDir Path dir) throws Exception {
        Path root = project(dir.resolve("p"));

        List<ModuleInfo> modules = new PomParser(root, new DependencyResolver()).parseProject();

        for (ModuleInfo m : modules) {
            Map<String, String> hashes = m.getInputPomHashes();
            assertThat(hashes).isNotEmpty();
            for (Map.Entry<String, String> e : hashes.entrySet()) {
                assertThat(e.getValue()).as(e.getKey())
                        .isEqualTo(oldHash(Files.readAllBytes(Path.of(e.getKey()))));
            }
        }
        // golden: a fixed content has a fixed hash, which a previous version of the state also holds
        assertThat(oldHash("<a/>".getBytes(StandardCharsets.UTF_8))).isEqualTo("29114363f749a0226b6988dda3ca2492");
        Files.writeString(root.resolve("c/pom.xml"), child("c") + "\n");
        assertThat(new PomParser(root, new DependencyResolver()).parseProject())
                .allSatisfy(m -> m.getInputPomHashes().forEach((pom, hash) -> {
                    try {
                        assertThat(hash).isEqualTo(oldHash(Files.readAllBytes(Path.of(pom))));
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }));
    }
}
