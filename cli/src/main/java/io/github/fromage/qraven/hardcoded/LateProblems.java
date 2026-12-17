package io.github.fromage.qraven.hardcoded;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

/**
 * Warnings raised after the parse phase (while generating) would otherwise be lost, and a path that failed to resolve
 * then must stop generation rather than give a build.jar with a truncated Class-Path. Shows them on stderr and records
 * them in generate.log.
 */
public final class LateProblems {

    private final PomParser parser;
    private final DependencyResolver resolver;
    private final Path logFile;
    private int shown;

    /** @param shown how many of the parser's warnings were already shown */
    public LateProblems(PomParser parser, DependencyResolver resolver, Path projectDir, int shown) {
        this.parser = parser;
        this.resolver = resolver;
        this.logFile = projectDir.resolve("target/qraven/generate.log");
        this.shown = shown;
    }

    /** Shows the warnings raised since the last call; throws if artifacts were found unresolved, after logging why. */
    public void report() {
        List<String> warnings = parser.getWarnings();
        StringBuilder log = new StringBuilder();
        if (warnings.size() > shown) {
            Status.eraseProgress();
            for (String w : warnings.subList(shown, warnings.size())) {
                System.err.println("WARNING: " + w);
                log.append("\nWarning: ").append(w);
            }
            shown = warnings.size();
        }
        String report = resolver.hasUnresolved() ? resolver.unresolvedReport() : null;
        if (report != null) {
            log.append("\nERROR: ").append(report);
        }
        if (log.length() > 0) {
            try {
                Files.createDirectories(logFile.getParent());
                Files.writeString(logFile, log.toString(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                // best effort, it is also printed
            }
        }
        if (report != null) {
            throw new DependencyResolver.UnresolvedDependenciesException(report);
        }
    }
}
