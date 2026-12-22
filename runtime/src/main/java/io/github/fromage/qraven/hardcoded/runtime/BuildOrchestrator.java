package io.github.fromage.qraven.hardcoded.runtime;

import io.github.fromage.qraven.hardcoded.LocalRepository;
import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

public class BuildOrchestrator {

    private static final String ESC = "\u001b[";
    private static final String BOLD = ESC + "1m";
    private static final String RED = ESC + "31m";
    private static final String GREEN = ESC + "32m";
    private static final String YELLOW = ESC + "33m";
    private static final String BLUE = ESC + "34m";
    private static final String MAGENTA = ESC + "35m";
    private static final String CYAN = ESC + "36m";
    private static final String DIM = ESC + "2m";
    private static final String BOLD_RED = ESC + "1;31m";
    private static final String BOLD_WHITE = ESC + "1;37m";
    private static final String RESET = ESC + "0m";

    private static final Set<String> JAVA_KEYWORDS = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char",
            "class", "const", "continue", "default", "do", "double", "else", "enum",
            "extends", "final", "finally", "float", "for", "goto", "if", "implements",
            "import", "instanceof", "int", "interface", "long", "native", "new",
            "package", "private", "protected", "public", "return", "short", "static",
            "strictfp", "super", "switch", "synchronized", "this", "throw", "throws",
            "transient", "try", "void", "volatile", "while", "var", "record", "sealed",
            "permits", "yield", "null", "true", "false");

    private static final int MAX_CASCADE_FAILURES_SHOWN = 10;

    private final int threadCount;
    private String logName = "build";

    public BuildOrchestrator(int threadCount) {
        this.threadCount = threadCount;
    }

    /** Name of the log file (without extension) in target/qraven; "build" by default, "bootstrap" for the bootstrap phase. */
    public BuildOrchestrator setLogName(String logName) {
        this.logName = logName;
        return this;
    }

    public void buildAll(List<ModuleBuild> modules, String projectsFilter, boolean alsoMake) {
        buildAll(modules, projectsFilter, alsoMake, false, false);
    }

    public void buildAll(List<ModuleBuild> modules, String projectsFilter, boolean alsoMake, boolean incremental) {
        buildAll(modules, projectsFilter, alsoMake, incremental, false);
    }

    public void buildAll(List<ModuleBuild> modules, String projectsFilter, boolean alsoMake,
                          boolean incremental, boolean noKotlin) {
        Map<String, ModuleBuild> byId = new LinkedHashMap<>();
        for (ModuleBuild m : modules) {
            byId.put(m.artifactId(), m);
        }

        wireDependencies(modules, byId);

        Map<String, String> installPathToArtifactId = new HashMap<>();
        for (ModuleBuild m : modules) {
            if (!"pom".equals(m.packaging())) {
                String installPath = LocalRepository.TOKEN + "/"
                        + m.groupId().replace('.', '/') + "/"
                        + m.artifactId() + "/"
                        + m.version() + "/"
                        + m.artifactId() + "-" + m.version() + ".jar";
                installPathToArtifactId.put(installPath, m.artifactId());
            }
        }

        if (projectsFilter != null) {
            modules = filterProjects(modules, byId, projectsFilter, alsoMake);
            Set<String> included = new LinkedHashSet<>();
            for (ModuleBuild m : modules) {
                included.add(m.artifactId());
            }
            for (ModuleBuild m : byId.values()) {
                if (!included.contains(m.artifactId())) {
                    m.markPreBuilt();
                }
            }
        }

        if (noKotlin) {
            Set<String> skipped = modulesNeedingKotlin(byId.values(), installPathToArtifactId);
            List<String> kotlinNames = new ArrayList<>();
            List<String> dependentNames = new ArrayList<>();
            for (ModuleBuild m : byId.values()) {
                if (skipped.contains(m.artifactId())) {
                    m.markPreBuilt();
                    (m.hasKotlinSources() ? kotlinNames : dependentNames).add(m.artifactId());
                }
            }
            if (!skipped.isEmpty()) {
                modules = new ArrayList<>(modules.stream()
                        .filter(m -> !skipped.contains(m.artifactId()))
                        .toList());
                System.out.println("Skipping " + kotlinNames.size() + " Kotlin module(s): "
                        + String.join(", ", kotlinNames));
                if (!dependentNames.isEmpty()) {
                    System.out.println("Skipping " + dependentNames.size() + " module(s) that depend on them: "
                            + String.join(", ", dependentNames));
                }
            }
        }

        checkForCycles(modules);
        Map<String, Integer> forwardReach = computeForwardReach(modules);
        Comparator<ModuleBuild> byPriority = Comparator.comparingInt(
                (ModuleBuild m) -> forwardReach.getOrDefault(m.artifactId(), 0)).reversed();
        for (ModuleBuild m : modules) {
            List<ModuleBuild> sorted = new ArrayList<>(m.getDependencies());
            sorted.sort(byPriority);
            m.setDependencies(sorted);
        }
        modules.sort(byPriority);

        Set<String> reactorInstallPaths = new HashSet<>(installPathToArtifactId.size());
        for (String path : installPathToArtifactId.keySet()) {
            reactorInstallPaths.add(ModuleBuild.resolvePath(path));
        }

        Set<String> allJars = new LinkedHashSet<>();
        for (ModuleBuild m : modules) {
            allJars.addAll(m.resolvedClasspath());
            allJars.addAll(m.resolvedAnnotationProcessorPaths());
            allJars.addAll(m.resolvedTestAnnotationProcessorPaths());
        }

        List<String> missing = allJars.stream()
                .filter(jar -> !reactorInstallPaths.contains(jar))
                .filter(jar -> !java.nio.file.Files.exists(java.nio.file.Path.of(jar)))
                .toList();
        if (!missing.isEmpty()) {
            System.err.println("ERROR: " + missing.size() + " dependency jar(s) not found:");
            missing.forEach(jar -> System.err.println("  " + jar));
            System.err.println("Run 'mvn dependency:go-offline' or check your local repository (" + LocalRepository.path() + ")");
            System.exit(1);
        }

        Set<String> willRebuild = incremental ? computeRebuildSet(modules, threadCount) : null;
        if (willRebuild != null) {
            for (ModuleBuild m : modules) {
                if (!willRebuild.contains(m.artifactId())) {
                    m.markPreBuilt();
                }
            }
        }
        int rebuildCount = willRebuild != null ? willRebuild.size() : modules.size();
        int effectiveThreads = Math.min(threadCount, Math.max(1, rebuildCount));
        boolean simpleMode = rebuildCount == 1;

        if (!modules.isEmpty() && rebuildCount > 0 && !simpleMode) {
            boolean needsJavaWarmup = modules.stream()
                    .filter(m -> m.hasJavaSources() || m.hasTestJavaSources())
                    .anyMatch(m -> willRebuild == null || willRebuild.contains(m.artifactId()));
            if (needsJavaWarmup) {
                modules.get(0).runtime.warmupClasspath(allJars);
            }
            // Kotlin warmup MUST happen upfront, before parallel compilation starts.
            // Without it, parallel kotlinc threads run while the JIT hasn't compiled
            // the compiler hot paths yet, making compilation much slower.
            boolean needsKotlinWarmup = modules.stream()
                    .filter(m -> m.hasKotlinSources() || m.hasTestKotlinSources())
                    .anyMatch(m -> willRebuild == null || willRebuild.contains(m.artifactId()));
            if (needsKotlinWarmup) {
                modules.get(0).runtime.warmupKotlin();
            }
            // gRPC codegen executables must be written before any module thread spawns a process,
            // otherwise a concurrent fork can make the exec of a just-copied file fail with ETXTBSY.
            long toolsStart = System.currentTimeMillis();
            List<CodegenToolPreparer.Tool> tools = CodegenToolPreparer.collect(modules.stream()
                    .filter(m -> willRebuild == null || willRebuild.contains(m.artifactId()))
                    .toList());
            if (!tools.isEmpty()) {
                int n = CodegenToolPreparer.prepare(tools,
                        modules.get(0).runtime.getProjectRoot().resolve("target/qraven/codegen-tools"));
                System.out.println("Prepared " + n + " codegen executable(s): "
                        + (System.currentTimeMillis() - toolsStart) + "ms");
            }
        }

        boolean noProgress = simpleMode || "true".equals(System.getProperty("no-progress"))
                || System.getProperties().containsKey("no-progress");
        ProgressDisplay progress = noProgress ? null : new ProgressDisplay(rebuildCount, effectiveThreads);

        AtomicInteger threadIndexCounter = new AtomicInteger();
        ConcurrentHashMap<Long, Integer> threadIndices = new ConcurrentHashMap<>();

        long orchestratorStart = System.currentTimeMillis();
        StringBuilder buildMsg = new StringBuilder();
        buildMsg.append("Building ").append(modules.size()).append(" module");
        if (modules.size() != 1) buildMsg.append("s");
        if (!simpleMode) {
            buildMsg.append(" with ").append(effectiveThreads).append(" threads");
        }
        if (incremental) {
            buildMsg.append(" (incremental, ").append(rebuildCount).append(" to rebuild)");
        }
        System.out.println(buildMsg);

        // Redirect System.out, System.err and JUL to build log so they don't break the progress bar.
        // ProgressDisplay already captured the original System.err at construction.
        Path logFile = modules.isEmpty() ? null
                : modules.get(0).runtime.getProjectRoot().resolve("target/qraven/" + logName + ".log");
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        PrintStream buildLog = null;
        Logger julRoot = Logger.getLogger("");
        Handler[] originalJulHandlers = julRoot.getHandlers();
        Handler buildLogHandler = null;
        if (logFile != null) {
            try {
                Files.createDirectories(logFile.getParent());
                try {
                    LogRotator.rotate(logFile.getParent(), logName);
                } catch (IOException e) {
                    // rotation is best-effort, the new log truncates the old one
                }
                buildLog = new PrintStream(
                        Files.newOutputStream(logFile, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING),
                        true);
                System.setOut(buildLog);
                System.setErr(buildLog);

                for (Handler h : originalJulHandlers) {
                    julRoot.removeHandler(h);
                }
                final PrintStream logOut = buildLog;
                buildLogHandler = new Handler() {
                    @Override
                    public void publish(LogRecord record) {
                        if (record != null && isLoggable(record)) {
                            logOut.println("[" + record.getLevel() + "] " + record.getLoggerName()
                                    + ": " + record.getMessage());
                        }
                    }

                    @Override
                    public void flush() {
                        logOut.flush();
                    }

                    @Override
                    public void close() {
                    }
                };
                julRoot.addHandler(buildLogHandler);
            } catch (IOException e) {
                buildLog = null;
            }
        }
        BuildStats stats = new BuildStats();
        long start = System.currentTimeMillis();

        try {
            if (simpleMode) {
                ModuleBuild toBuild = modules.get(0);
                if (willRebuild != null) {
                    for (ModuleBuild m : modules) {
                        if (willRebuild.contains(m.artifactId())) {
                            toBuild = m;
                            break;
                        }
                    }
                }
                toBuild.setProgress(null, stats, null, null, 1, incremental);
                toBuild.buildDirect();
            } else {
                ExecutorService executor = Executors.newFixedThreadPool(effectiveThreads);
                try {
                    for (ModuleBuild m : modules) {
                        m.setProgress(progress, stats, threadIndices, threadIndexCounter, effectiveThreads, incremental);
                    }
                    CompletableFuture<?>[] allFutures = modules.stream()
                            .map(m -> m.buildAsync(executor))
                            .toArray(CompletableFuture[]::new);
                    awaitBuilds(modules, allFutures);
                } finally {
                    executor.shutdown();
                }
            }
        } finally {
            // Restore System.out, System.err and JUL before stopping progress
            System.setOut(originalOut);
            System.setErr(originalErr);
            if (buildLogHandler != null) {
                julRoot.removeHandler(buildLogHandler);
            }
            for (Handler h : originalJulHandlers) {
                julRoot.addHandler(h);
            }
            // Nothing writes to the log any more; closed here so that a build that throws does not leak it.
            // (Closing twice is harmless: the normal path closes again before appending the failure summary.)
            if (buildLog != null) {
                buildLog.close();
            }

            if (!modules.isEmpty()) {
                long closeStart = System.currentTimeMillis();
                modules.get(0).runtime.close();
                long closeElapsed = System.currentTimeMillis() - closeStart;
                if (closeElapsed > 50) {
                    originalErr.println("[timing] runtime.close(): " + closeElapsed + "ms");
                }
            }
            if (progress != null) progress.stop();
        }

        long elapsed = System.currentTimeMillis() - start;
        System.out.println("[timing] orchestrator wall clock: " + (System.currentTimeMillis() - orchestratorStart) + "ms");
        List<String> directFailures = new ArrayList<>();
        List<String> cascadeFailures = new ArrayList<>();
        int succeeded = 0;
        int skippedIncremental = 0;
        for (ModuleBuild m : modules) {
            if (m.didSucceed()) {
                succeeded++;
                if (m.wasSkippedIncremental()) {
                    skippedIncremental++;
                }
            } else {
                boolean hasFailed = m.getDependencies().stream().anyMatch(d -> !d.didSucceed())
                        || m.getTestDependencies().stream().anyMatch(d -> !d.didSucceed())
                        || m.getBuildOrderDependencies().stream().anyMatch(d -> !d.didSucceed());
                if (hasFailed) {
                    cascadeFailures.add(m.artifactId());
                } else {
                    directFailures.add(m.artifactId());
                }
            }
        }
        StringBuilder summary = new StringBuilder();
        summary.append("Build completed in ").append(elapsed).append("ms: ")
                .append(succeeded).append(" succeeded");
        if (skippedIncremental > 0) {
            summary.append(" (").append(skippedIncremental).append(" up-to-date)");
        }
        summary.append(", ").append(directFailures.size()).append(" failed, ")
                .append(cascadeFailures.size()).append(" skipped (cascade)");
        System.out.println(summary);
        String phaseSummary = stats.summary();
        if (!phaseSummary.isEmpty()) {
            System.out.println(phaseSummary);
        }
        if (!modules.isEmpty()) {
            System.out.println(modules.get(0).runtime.apCacheStats());
        }
        // Close the build log stream before appending the failure summary,
        // otherwise the still-open PrintStream can interfere with the append
        if (buildLog != null) {
            buildLog.close();
        }
        if (!directFailures.isEmpty()) {
            System.err.println(BOLD + RED + "Direct failures: " + RESET + RED
                    + String.join(", ", directFailures) + RESET);
            if (logFile != null) {
                try {
                    try (PrintWriter pw = new PrintWriter(Files.newBufferedWriter(logFile,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND))) {
                        pw.println();
                        pw.println("=== BUILD FAILURE SUMMARY ===");
                        pw.println("Build completed in " + elapsed + "ms: " + succeeded + " succeeded, "
                                + directFailures.size() + " failed, " + cascadeFailures.size()
                                + " skipped (cascade)");
                        pw.println();
                        pw.println("Direct failures: " + String.join(", ", directFailures));
                        pw.println();
                        // Only direct failures are detailed: a module skipped because a dependency failed
                        // adds nothing, and is named in the cascade list below.
                        for (ModuleBuild m : modules) {
                            if (directFailures.contains(m.artifactId())) {
                                pw.println(failureReport(m));
                            }
                        }
                        if (!cascadeFailures.isEmpty()) {
                            pw.println();
                            pw.println("Cascade failures (" + cascadeFailures.size() + "): "
                                    + String.join(", ", cascadeFailures));
                        }
                    }
                } catch (IOException e) {
                    // ignore append failure
                }
            }
            String projectRoot = modules.get(0).runtime.getProjectRoot().toString() + "/";
            System.err.println();
            for (ModuleBuild m : modules) {
                if (directFailures.contains(m.artifactId())) {
                    printFormattedError(failureReport(m), projectRoot);
                }
            }
        }
        if (!cascadeFailures.isEmpty()) {
            // build.log has the full list; the terminal gets a short one
            boolean truncate = logFile != null && cascadeFailures.size() > MAX_CASCADE_FAILURES_SHOWN;
            String shown = truncate
                    ? String.join(", ", cascadeFailures.subList(0, MAX_CASCADE_FAILURES_SHOWN))
                            + ", ... and " + (cascadeFailures.size() - MAX_CASCADE_FAILURES_SHOWN)
                            + " more (full list in " + logFile.getFileName() + ")"
                    : String.join(", ", cascadeFailures);
            System.err.println(YELLOW + "Cascade failures (" + cascadeFailures.size() + "): " + shown + RESET);
        }
        if (!directFailures.isEmpty()) {
            System.exit(1);
        }
    }

    /**
     * Waits for every module's build. A module that failed inside doBuild has already recorded why; one whose
     * build threw anywhere else (for example in doTestCompilation before its try block) has not, so the exception
     * becomes its failure message and the summary can say why it failed.
     */
    public static void awaitBuilds(List<ModuleBuild> modules, CompletableFuture<?>[] futures) {
        for (int i = 0; i < futures.length; i++) {
            try {
                futures[i].join();
            } catch (Exception e) {
                modules.get(i).recordFailureIfAbsent(e);
            }
        }
    }

    /** The failure message to report for a module that failed on its own; never null. */
    public static String failureReport(ModuleBuild m) {
        String message = m.getFailureMessage();
        return message != null ? message : "[" + m.artifactId() + "] FAILED: no failure message was recorded";
    }

    private static void printFormattedError(String message, String projectRoot) {
        String[] lines = message.split("\n");
        boolean firstLine = true;
        boolean prevWasError = false;
        boolean nextIsSource = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (firstLine) {
                // [module] FAILED after Xms: ...
                int colonIdx = trimmed.indexOf(": ", trimmed.indexOf("]") + 1);
                if (colonIdx > 0) {
                    String header = trimmed.substring(0, colonIdx);
                    String detail = trimmed.substring(colonIdx + 2);
                    System.err.println(BOLD_RED + header + ": " + RESET + RED + detail + RESET);
                } else {
                    System.err.println(BOLD_RED + trimmed + RESET);
                }
                firstLine = false;
                continue;
            }

            // Detect error/warning lines: /path/File.java:123: error: message
            if (trimmed.matches(".+\\.\\w+:\\d+: (error|warning):.*")) {
                if (prevWasError) {
                    System.err.println();
                }
                prevWasError = true;
                nextIsSource = true;
                String relative = trimmed.startsWith(projectRoot)
                        ? trimmed.substring(projectRoot.length()) : trimmed;
                int firstColon = relative.indexOf(':');
                int secondColon = relative.indexOf(':', firstColon + 1);
                int thirdColon = relative.indexOf(':', secondColon + 1);
                if (firstColon > 0 && secondColon > firstColon && thirdColon > secondColon) {
                    String file = relative.substring(0, firstColon);
                    String lineNum = relative.substring(firstColon + 1, secondColon);
                    String severity = relative.substring(secondColon + 1, thirdColon).trim();
                    String msg = relative.substring(thirdColon + 1);
                    String sevColor = severity.equals("error") ? BOLD_RED : YELLOW;
                    System.err.println("  " + CYAN + file + RESET + DIM + ":" + RESET
                            + BOLD_WHITE + lineNum + RESET + DIM + ": " + RESET
                            + sevColor + severity + RESET + DIM + ":" + RESET + msg);
                } else {
                    System.err.println("  " + CYAN + relative + RESET);
                }
            } else if (trimmed.startsWith("symbol:") || trimmed.startsWith("location:")) {
                nextIsSource = false;
                int colon = trimmed.indexOf(':');
                String key = trimmed.substring(0, colon + 1);
                String value = trimmed.substring(colon + 1);
                System.err.println("    " + DIM + key + RESET + value);
            } else if (trimmed.equals("^")) {
                nextIsSource = false;
                System.err.println(RED + line + RESET);
            } else if (trimmed.contains("^") && trimmed.replaceAll("[\\s^]", "").isEmpty()) {
                nextIsSource = false;
                System.err.println(RED + line + RESET);
            } else if (trimmed.startsWith("Caused by:")) {
                nextIsSource = false;
                System.err.println("  " + DIM + trimmed + RESET);
            } else if (trimmed.startsWith("method ") || trimmed.startsWith("(")) {
                nextIsSource = false;
                System.err.println("    " + DIM + trimmed + RESET);
            } else if (nextIsSource && !trimmed.isEmpty()) {
                nextIsSource = false;
                int indent = line.indexOf(trimmed);
                System.err.println(line.substring(0, indent) + highlightJava(trimmed));
            } else {
                nextIsSource = false;
                System.err.println(line);
            }
        }
        System.err.println();
    }

    private static String highlightJava(String line) {
        StringBuilder result = new StringBuilder();
        int i = 0;
        int len = line.length();
        while (i < len) {
            char c = line.charAt(i);

            if (c == '"' || c == '\'') {
                int start = i;
                char quote = c;
                i++;
                while (i < len && line.charAt(i) != quote) {
                    if (line.charAt(i) == '\\') i++;
                    i++;
                }
                if (i < len) i++;
                result.append(GREEN).append(line, start, i).append(RESET);
                continue;
            }

            if (c == '@' && i + 1 < len && Character.isJavaIdentifierStart(line.charAt(i + 1))) {
                int start = i;
                i++;
                while (i < len && Character.isJavaIdentifierPart(line.charAt(i))) i++;
                result.append(YELLOW).append(line, start, i).append(RESET);
                continue;
            }

            if (c == '/' && i + 1 < len && line.charAt(i + 1) == '/') {
                result.append(DIM).append(line, i, len).append(RESET);
                i = len;
                continue;
            }

            if (Character.isJavaIdentifierStart(c)) {
                int start = i;
                while (i < len && Character.isJavaIdentifierPart(line.charAt(i))) i++;
                String word = line.substring(start, i);
                if (JAVA_KEYWORDS.contains(word)) {
                    result.append(MAGENTA).append(word).append(RESET);
                } else {
                    result.append(word);
                }
                continue;
            }

            if (Character.isDigit(c)) {
                int start = i;
                while (i < len && (Character.isDigit(line.charAt(i)) || line.charAt(i) == '.'
                        || line.charAt(i) == 'L' || line.charAt(i) == 'f'
                        || line.charAt(i) == 'x' || line.charAt(i) == 'X'
                        || (line.charAt(i) >= 'a' && line.charAt(i) <= 'f')
                        || (line.charAt(i) >= 'A' && line.charAt(i) <= 'F'))) i++;
                result.append(CYAN).append(line, start, i).append(RESET);
                continue;
            }

            result.append(c);
            i++;
        }
        return result.toString();
    }

    /**
     * Fails with the module names when the scheduler would hang. In {@code ModuleBuild.buildAsync} a module's
     * main build waits only for the main build of its {@code getDependencies()}, and its test compilation
     * (the module's own future) waits for the main build of the test and build-order dependencies and for the
     * whole future of the test-jar dependencies. So only a cycle over the main dependencies or over the
     * test-jar dependencies can hang; test and build-order edges, and the deployment classpath wiring,
     * never block a main build and are legitimately part of back edges (a test-scope dependency on a module that
     * depends on this one through its extension wiring).
     */
    public static void checkForCycles(List<ModuleBuild> modules) {
        checkForCycles(modules, ModuleBuild::getDependencies);
        checkForCycles(modules, ModuleBuild::getTestJarDependencies);
    }

    private static void checkForCycles(List<ModuleBuild> modules,
                                       java.util.function.Function<ModuleBuild, List<ModuleBuild>> edges) {
        Map<ModuleBuild, Boolean> state = new java.util.IdentityHashMap<>(); // TRUE = on the path, FALSE = done
        Deque<ModuleBuild> path = new ArrayDeque<>();
        for (ModuleBuild m : modules) {
            if (!state.containsKey(m)) {
                findCycle(m, edges, state, path);
            }
        }
    }

    private static void findCycle(ModuleBuild m, java.util.function.Function<ModuleBuild, List<ModuleBuild>> edges,
                                  Map<ModuleBuild, Boolean> state, Deque<ModuleBuild> path) {
        state.put(m, Boolean.TRUE);
        path.addLast(m);
        for (ModuleBuild d : edges.apply(m)) {
            Boolean s = state.get(d);
            if (s == null) {
                findCycle(d, edges, state, path);
            } else if (s) {
                List<String> cycle = new ArrayList<>();
                boolean in = false;
                for (ModuleBuild v : path) {
                    in |= v == d;
                    if (in) cycle.add(v.artifactId());
                }
                cycle.add(d.artifactId());
                throw new IllegalStateException("Dependency cycle between modules (the build would hang): "
                        + String.join(" -> ", cycle));
            }
        }
        path.removeLast();
        state.put(m, Boolean.FALSE);
    }

    private Map<String, Integer> computeForwardReach(List<ModuleBuild> modules) {
        Map<String, List<String>> dependents = new HashMap<>();
        for (ModuleBuild m : modules) {
            for (ModuleBuild dep : m.getDependencies()) {
                dependents.computeIfAbsent(dep.artifactId(), k -> new ArrayList<>()).add(m.artifactId());
            }
            for (ModuleBuild dep : m.getTestDependencies()) {
                dependents.computeIfAbsent(dep.artifactId(), k -> new ArrayList<>()).add(m.artifactId());
            }
            for (ModuleBuild dep : m.getBuildOrderDependencies()) {
                dependents.computeIfAbsent(dep.artifactId(), k -> new ArrayList<>()).add(m.artifactId());
            }
        }
        Map<String, Integer> result = new HashMap<>();
        for (ModuleBuild m : modules) {
            computeForwardReachRecursive(m.artifactId(), dependents, result);
        }
        return result;
    }

    private int computeForwardReachRecursive(String id, Map<String, List<String>> dependents,
                                              Map<String, Integer> cache) {
        if (cache.containsKey(id)) {
            return cache.get(id);
        }
        cache.put(id, 0);
        int max = 0;
        for (String depId : dependents.getOrDefault(id, List.of())) {
            max = Math.max(max, 1 + computeForwardReachRecursive(depId, dependents, cache));
        }
        cache.put(id, max);
        return max;
    }

    private List<ModuleBuild> filterProjects(List<ModuleBuild> allModules,
                                              Map<String, ModuleBuild> byId, String filter,
                                              boolean alsoMake) {
        Set<String> selectors = new LinkedHashSet<>();
        for (String s : filter.split(",")) {
            selectors.add(s.trim());
        }

        Set<String> selected = new LinkedHashSet<>();
        for (ModuleBuild m : allModules) {
            for (String sel : selectors) {
                if (sel.contains(":")) {
                    if ((m.groupId() + ":" + m.artifactId()).equals(sel)) {
                        selected.add(m.artifactId());
                    }
                } else if (sel.equals(m.artifactId())) {
                    selected.add(m.artifactId());
                } else if (m.baseDir().toString().equals(sel)
                        || m.baseDir().toString().endsWith("/" + sel)) {
                    selected.add(m.artifactId());
                }
            }
        }

        Set<String> needed = new LinkedHashSet<>(selected);
        if (alsoMake) {
            boolean changed = true;
            while (changed) {
                changed = false;
                for (String id : new ArrayList<>(needed)) {
                    ModuleBuild m = byId.get(id);
                    if (m == null) continue;
                    for (ModuleBuild dep : m.getDependencies()) {
                        if (needed.add(dep.artifactId())) {
                            changed = true;
                        }
                    }
                    for (ModuleBuild dep : m.getTestDependencies()) {
                        if (needed.add(dep.artifactId())) {
                            changed = true;
                        }
                    }
                    for (ModuleBuild dep : m.getBuildOrderDependencies()) {
                        if (needed.add(dep.artifactId())) {
                            changed = true;
                        }
                    }
                }
            }
        }

        List<ModuleBuild> filtered = new ArrayList<>();
        for (ModuleBuild m : allModules) {
            if (needed.contains(m.artifactId())) {
                filtered.add(m);
            }
        }

        if (alsoMake) {
            System.out.println("Filtered to " + filtered.size() + " modules (" +
                    selected.size() + " selected + " + (filtered.size() - selected.size()) + " dependencies)");
        } else {
            System.out.println("Filtered to " + filtered.size() + " modules");
        }
        return filtered;
    }

    /**
     * Runs a per-item check, which reads the file system, on at most {@code threads} threads. The result has one entry
     * per item, in the order of the items, whatever the order the checks finish in, so it is the same as running the
     * checks one after the other. An exception thrown by a check is rethrown to the caller, as when run serially.
     * Each item is checked by one thread only.
     */
    public static <T> List<String> checkInParallel(List<T> items, java.util.function.Function<T, String> check,
                                                   int threads) {
        int n = items.size();
        int poolSize = Math.min(threads, n);
        List<String> results = new ArrayList<>(n);
        if (poolSize <= 1) {
            for (T item : items) {
                results.add(check.apply(item));
            }
            return results;
        }
        ExecutorService pool = Executors.newFixedThreadPool(poolSize);
        try {
            List<java.util.concurrent.Future<String>> futures = new ArrayList<>(n);
            for (T item : items) {
                futures.add(pool.submit(() -> check.apply(item)));
            }
            for (java.util.concurrent.Future<String> f : futures) {
                try {
                    results.add(f.get());
                } catch (java.util.concurrent.ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof RuntimeException re) throw re;
                    if (cause instanceof Error err) throw err;
                    throw new IllegalStateException(cause);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while checking the modules for changes", e);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return results;
    }

    private static Set<String> computeRebuildSet(List<ModuleBuild> modules, int threads) {
        Map<String, List<ModuleBuild>> dependents = new HashMap<>();
        for (ModuleBuild m : modules) {
            for (ModuleBuild dep : m.getDependencies()) {
                dependents.computeIfAbsent(dep.artifactId(), k -> new ArrayList<>()).add(m);
            }
            for (ModuleBuild dep : m.getTestDependencies()) {
                dependents.computeIfAbsent(dep.artifactId(), k -> new ArrayList<>()).add(m);
            }
            for (ModuleBuild dep : m.getBuildOrderDependencies()) {
                dependents.computeIfAbsent(dep.artifactId(), k -> new ArrayList<>()).add(m);
            }
        }
        Set<String> willRebuild = new LinkedHashSet<>();
        java.util.LinkedList<String> queue = new java.util.LinkedList<>();
        boolean explain = System.getProperty("qraven.explain-rebuild") != null;
        List<String> reasons = checkInParallel(modules, ModuleBuild::changedSourcesReason, threads);
        for (int i = 0; i < modules.size(); i++) {
            ModuleBuild m = modules.get(i);
            String reason = reasons.get(i);
            if (reason != null) {
                if (explain) {
                    System.out.println("[incremental] " + m.artifactId() + ": " + reason);
                }
                willRebuild.add(m.artifactId());
                queue.add(m.artifactId());
            }
        }
        while (!queue.isEmpty()) {
            String id = queue.poll();
            for (ModuleBuild dep : dependents.getOrDefault(id, List.of())) {
                if (willRebuild.add(dep.artifactId())) {
                    queue.add(dep.artifactId());
                }
            }
        }
        return willRebuild;
    }

    /**
     * The modules to leave out with {@code --no-kotlin}: those with Kotlin sources, and the modules that can't be
     * built without them, i.e. that have one of them as a compile or test dependency, directly or through another
     * such module, or that builds the application or generates code with the Quarkus deployment classpath when it has one (the
     * jar won't exist). An optional dependency doesn't count: a module doesn't need it to build, and its jar is simply
     * left off the classpath when it wasn't built.
     *
     * @param installPathToArtifactId the module each reactor jar, as a deployment classpath entry, belongs to
     */
    public static Set<String> modulesNeedingKotlin(Collection<ModuleBuild> modules,
                                                   Map<String, String> installPathToArtifactId) {
        Set<String> skipped = new LinkedHashSet<>();
        for (ModuleBuild m : modules) {
            if (m.hasKotlinSources()) skipped.add(m.artifactId());
        }
        boolean changed = !skipped.isEmpty();
        while (changed) {
            changed = false;
            for (ModuleBuild m : modules) {
                if (skipped.contains(m.artifactId())) continue;
                if (hardDependencyIds(m).stream().anyMatch(skipped::contains)
                        || deploymentModuleIds(m, installPathToArtifactId).stream().anyMatch(skipped::contains)) {
                    skipped.add(m.artifactId());
                    changed = true;
                }
            }
        }
        return skipped;
    }

    private static Set<String> deploymentModuleIds(ModuleBuild m, Map<String, String> installPathToArtifactId) {
        Set<String> ids = new HashSet<>();
        // an extension's descriptor tolerates a deployment jar that wasn't built; building or generating code doesn't
        if (m.hasGenerateCodeGoal() || m.hasGenerateCodeTestsGoal() || m.hasQuarkusBuildPlugin()) {
            for (String path : m.deploymentClasspath()) {
                String id = installPathToArtifactId.get(reactorKey(path));
                if (id != null) ids.add(id);
            }
        }
        return ids;
    }

    private static Set<String> hardDependencyIds(ModuleBuild m) {
        Set<String> ids = new HashSet<>(m.moduleDependencyIds());
        ids.removeAll(m.optionalModuleDependencyIds());
        ids.addAll(m.testModuleDependencyIds());
        ids.addAll(m.testJarModuleDependencyIds());
        ids.addAll(m.buildOrderModuleDependencyIds());
        return ids;
    }

    /** A classpath entry as the keys of the install paths write it: $M2 for the local repository, whatever way it was written. */
    private static String reactorKey(String path) {
        return LocalRepository.portable(ModuleBuild.resolvePath(path));
    }

    public static void wireDependencies(List<ModuleBuild> modules, Map<String, ModuleBuild> byId) {
        Map<String, String> installPathToArtifactId = new HashMap<>();
        for (ModuleBuild m : modules) {
            if (!"pom".equals(m.packaging())) {
                String installPath = LocalRepository.TOKEN + "/"
                        + m.groupId().replace('.', '/') + "/"
                        + m.artifactId() + "/"
                        + m.version() + "/"
                        + m.artifactId() + "-" + m.version() + ".jar";
                installPathToArtifactId.put(installPath, m.artifactId());
            }
        }

        for (ModuleBuild m : modules) {
            List<String> allDepIds = new ArrayList<>(m.moduleDependencyIds());
            for (String optId : m.optionalModuleDependencyIds()) {
                if (byId.containsKey(optId) && !allDepIds.contains(optId)) {
                    allDepIds.add(optId);
                }
            }
            if (m.hasExtensionPlugin() || m.hasGenerateCodeGoal() || m.hasGenerateCodeTestsGoal()
                    || m.hasQuarkusBuildPlugin()) {
                for (String path : m.deploymentClasspath()) {
                    String reactorId = installPathToArtifactId.get(reactorKey(path));
                    if (reactorId != null && !allDepIds.contains(reactorId)) {
                        allDepIds.add(reactorId);
                    }
                }
            }
            // Modules that provide the source generators must be built first, but are not on the classpath
            for (String path : m.generatorClasspath()) {
                String reactorId = installPathToArtifactId.get(reactorKey(path));
                if (reactorId != null && !allDepIds.contains(reactorId)) {
                    allDepIds.add(reactorId);
                }
            }
            List<String> unresolved = allDepIds.stream()
                    .filter(id -> !byId.containsKey(id))
                    .toList();
            if (!unresolved.isEmpty()) {
                System.err.println("WARNING: " + m.artifactId()
                        + " has unresolved reactor dependencies: " + unresolved);
            }
            List<ModuleBuild> deps = allDepIds.stream()
                    .map(byId::get)
                    .filter(Objects::nonNull)
                    .toList();
            m.setDependencies(deps);

            // Only exclude test deps that addReactorJars actually walks (compile deps).
            // Deployment modules added to allDepIds for build ordering must NOT be excluded
            // here — addReactorJars skips them, so they must be on the test classpath.
            Set<String> compileDepIds = new HashSet<>(m.moduleDependencyIds());
            compileDepIds.addAll(m.optionalModuleDependencyIds());
            List<ModuleBuild> testDeps = m.testModuleDependencyIds().stream()
                    .map(byId::get)
                    .filter(Objects::nonNull)
                    .filter(d -> !compileDepIds.contains(d.artifactId()))
                    .toList();
            m.setTestDependencies(testDeps);

            m.setBuildOrderDependencies(m.buildOrderModuleDependencyIds().stream()
                    .map(byId::get)
                    .filter(Objects::nonNull)
                    .toList());

            List<ModuleBuild> testJarDeps = m.testJarModuleDependencyIds().stream()
                    .map(byId::get)
                    .filter(Objects::nonNull)
                    .toList();
            m.setTestJarDependencies(testJarDeps);
        }
    }
}
