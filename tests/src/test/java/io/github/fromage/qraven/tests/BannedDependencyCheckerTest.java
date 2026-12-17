package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.runtime.BannedDependencyChecker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class BannedDependencyCheckerTest {

    @Test
    void missingRulesAreReported(@TempDir Path root) {
        PrintStream orig = System.err;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        System.setErr(new PrintStream(buf, true));
        try {
            new BannedDependencyChecker(root);
        } finally {
            System.setErr(orig);
        }
        assertThat(buf.toString()).contains("banned dependency rules not found")
                .contains("quarkus-banned-dependencies.xml");
    }
}
