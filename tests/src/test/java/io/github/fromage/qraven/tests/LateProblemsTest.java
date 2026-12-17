package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.LateProblems;
import io.github.fromage.qraven.hardcoded.PomParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LateProblemsTest {

    private static final String MISSING = "io.github.fromage.qraven.nonexistent";

    @Test
    void warningsRaisedAfterParsing_areShownOnceAndLogged(@TempDir Path projectDir) throws IOException {
        DependencyResolver resolver = new DependencyResolver();
        PomParser parser = new PomParser(projectDir, resolver);
        LateProblems late = new LateProblems(parser, resolver, projectDir, parser.getWarnings().size());

        // raised after the parse phase, like a classified artifact that cannot be downloaded while generating
        resolver.resolveClassifiedArtifact(MISSING, "missing", "1.0", "linux", "exe");
        assertThat(parser.getWarnings()).hasSize(1);

        String err = captureStderr(late::report);
        assertThat(err).contains("WARNING: ").contains(MISSING + ":missing");
        assertThat(Files.readString(projectDir.resolve("target/qraven/generate.log")))
                .contains("Warning: ").contains(MISSING + ":missing");

        // already shown: not repeated
        assertThat(captureStderr(late::report)).isEmpty();
    }

    @Test
    void unresolvedArtifacts_areLoggedAndFail(@TempDir Path projectDir) throws IOException {
        DependencyResolver resolver = new DependencyResolver();
        PomParser parser = new PomParser(projectDir, resolver);
        LateProblems late = new LateProblems(parser, resolver, projectDir, 0);
        resolver.resolveAnnotationProcessorPath(MISSING, "missing", "1.0", null);

        assertThatThrownBy(late::report)
                .isInstanceOf(DependencyResolver.UnresolvedDependenciesException.class)
                .hasMessageContaining(MISSING + ":missing");
        assertThat(Files.readString(projectDir.resolve("target/qraven/generate.log")))
                .contains("ERROR: ").contains(MISSING + ":missing");
    }

    private static String captureStderr(Runnable r) {
        PrintStream original = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        System.setErr(new PrintStream(out, true));
        try {
            r.run();
        } finally {
            System.setErr(original);
        }
        return out.toString();
    }
}
