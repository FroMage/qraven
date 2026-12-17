package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.DependencyResolver;

import org.eclipse.aether.repository.RemoteRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExecutableChecksumTest {

    @TempDir
    Path tmp;

    private void publish(String artifactId, String sha1) throws Exception {
        Path dir = tmp.resolve("remote/org/example/" + artifactId + "/1.0");
        Files.createDirectories(dir);
        byte[] content = "#!/bin/sh\necho protoc\n".getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve(artifactId + "-1.0-linux-x86_64.exe"), content);
        if (sha1 != null) {
            String value = sha1.equals("good")
                    ? HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(content))
                    : "0000000000000000000000000000000000000000";
            Files.writeString(dir.resolve(artifactId + "-1.0-linux-x86_64.exe.sha1"), value);
        }
    }

    private DependencyResolver resolver(List<String> warnings) throws Exception {
        RemoteRepository repo = new RemoteRepository.Builder("local", "default",
                tmp.resolve("remote").toUri().toString()).build();
        Constructor<DependencyResolver> c = DependencyResolver.class.getDeclaredConstructor(Path.class, List.class);
        c.setAccessible(true);
        DependencyResolver r = c.newInstance(tmp.resolve("m2"), List.of(repo));
        r.setWarningConsumer(warnings::add);
        return r;
    }

    @Test
    void wrongPublishedChecksumFailsTheBuild() throws Exception {
        publish("bad", "bad");
        List<String> warnings = new ArrayList<>();
        DependencyResolver resolver = resolver(warnings);
        assertThatThrownBy(() -> resolver.resolveClassifiedArtifact("org.example", "bad", "1.0",
                "linux-x86_64", "exe")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Checksum mismatch");
    }

    @Test
    void rightPublishedChecksumPasses() throws Exception {
        publish("good", "good");
        List<String> warnings = new ArrayList<>();
        Path p = resolver(warnings).resolveClassifiedArtifact("org.example", "good", "1.0", "linux-x86_64", "exe");
        assertThat(p).exists();
        assertThat(warnings).isEmpty();
    }

    @Test
    void missingChecksumPassesWithAWarning() throws Exception {
        publish("none", null);
        List<String> warnings = new ArrayList<>();
        Path p = resolver(warnings).resolveClassifiedArtifact("org.example", "none", "1.0", "linux-x86_64", "exe");
        assertThat(p).exists();
        assertThat(warnings).anyMatch(w -> w.contains("No checksum published"));
    }
}
