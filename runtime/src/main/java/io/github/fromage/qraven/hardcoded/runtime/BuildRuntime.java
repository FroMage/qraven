package io.github.fromage.qraven.hardcoded.runtime;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import javax.tools.StandardLocation;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Enumeration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.jboss.jandex.Index;
import org.jboss.jandex.IndexWriter;
import org.jboss.jandex.Indexer;

public class BuildRuntime {

    private static final Set<String> BINARY_EXTENSIONS = Set.of(
            "jpg", "jpeg", "png", "gif", "bmp", "ico", "tiff", "tif", "wbmp", "jp2", "webp",
            "ttf", "otf", "eot", "woff", "woff2",
            "pdf", "zip", "gz", "tar", "jar", "war", "ear", "rar", "7z",
            "class", "so", "dll", "dylib", "o", "a",
            "ser", "idx", "jks", "p12", "pfx", "keystore", "truststore",
            "db", "sqlite", "bin", "dat",
            "mp3", "mp4", "wav", "ogg", "flac", "avi", "mkv", "mov",
            "psd", "ai", "eps", "raw", "cr2", "nef",
            "exe", "msi", "dmg", "deb", "rpm"
    );

    private final Path projectRoot;
    private final JavaCompiler compiler;
    private final boolean jrtUnavailable;
    private final List<File> platformClasspath;
    private final ConcurrentHashMap<Long, StandardJavaFileManager> fileManagers = new ConcurrentHashMap<>();
    private volatile CodeStyleHelper codeStyleHelper;
    private volatile BannedDependencyChecker bannedDepChecker;
    private String jdtFormatterClasspath;
    private String ktfmtClasspath;

    public BuildRuntime(Path projectRoot) {
        this.projectRoot = projectRoot;
        if (System.getProperty("java.home") == null) {
            String javaHome = System.getenv("JAVA_HOME");
            if (javaHome != null) {
                System.setProperty("java.home", javaHome);
            }
        }
        this.compiler = ToolProvider.getSystemJavaCompiler();
        if (this.compiler == null) {
            throw new RuntimeException("No Java compiler available - ensure you are running on a JDK (set JAVA_HOME)");
        }
        this.jrtUnavailable = !isJrtAvailable();
        if (jrtUnavailable) {
            this.platformClasspath = buildPlatformClasspath();
        } else {
            this.platformClasspath = List.of();
        }
    }

    private static boolean isJrtAvailable() {
        try {
            java.nio.file.FileSystems.getFileSystem(java.net.URI.create("jrt:/"));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private List<File> buildPlatformClasspath() {
        String javaHome = System.getenv("JAVA_HOME");
        if (javaHome == null) return List.of();
        Path jmodsDir = Path.of(javaHome, "jmods");
        if (!Files.isDirectory(jmodsDir)) return List.of();

        long start = System.currentTimeMillis();
        try {
            Path moduleJarsDir = Files.createTempDirectory("platform-modules");
            moduleJarsDir.toFile().deleteOnExit();
            int count = 0;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(jmodsDir, "*.jmod")) {
                for (Path jmod : ds) {
                    String modName = jmod.getFileName().toString();
                    modName = modName.substring(0, modName.length() - ".jmod".length());
                    Path moduleJar = moduleJarsDir.resolve(modName + ".jar");
                    moduleJar.toFile().deleteOnExit();
                    try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jmod.toFile());
                         OutputStream fos = Files.newOutputStream(moduleJar);
                         JarOutputStream jos = new JarOutputStream(fos)) {
                        var entries = zf.entries();
                        while (entries.hasMoreElements()) {
                            var entry = entries.nextElement();
                            String name = entry.getName();
                            if (name.startsWith("classes/") && !entry.isDirectory()) {
                                String classEntry = name.substring("classes/".length());
                                jos.putNextEntry(new JarEntry(classEntry));
                                try (InputStream is = zf.getInputStream(entry)) {
                                    is.transferTo(jos);
                                }
                                jos.closeEntry();
                            }
                        }
                    }
                    count++;
                }
            }
            long elapsed = System.currentTimeMillis() - start;
            System.out.println("Platform modules extracted in " + elapsed + "ms (" + count + " modules)");
            return List.of(moduleJarsDir.toFile());
        } catch (IOException e) {
            System.err.println("Warning: failed to extract platform classes: " + e.getMessage());
            return List.of();
        }
    }

    public void warmupClasspath(Set<String> allJars) {
        long start = System.currentTimeMillis();
        StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, null);
        try {
            List<File> jarFiles = allJars.stream()
                    .map(File::new)
                    .filter(File::exists)
                    .toList();
            fm.setLocation(StandardLocation.CLASS_PATH, jarFiles);
            fm.list(StandardLocation.CLASS_PATH, "", java.util.EnumSet.of(JavaFileObject.Kind.CLASS), false);
        } catch (IOException e) {
            // warmup is best-effort
        } finally {
            try { fm.close(); } catch (IOException e) { /* ignore */ }
        }
        long classpathTime = System.currentTimeMillis() - start;

        long ctSymStart = System.currentTimeMillis();
        Path ctSymFile = Path.of(System.getProperty("java.home"), "lib", "ct.sym");
        if (Files.exists(ctSymFile)) {
            try (java.nio.file.FileSystem fs = java.nio.file.FileSystems.newFileSystem(ctSymFile, (ClassLoader) null);
                 DirectoryStream<Path> dir =
                         Files.newDirectoryStream(fs.getRootDirectories().iterator().next())) {
                for (Path section : dir) {
                    try (DirectoryStream<Path> modules = Files.newDirectoryStream(section)) {
                        for (Path module : modules) {
                            // walk entries to prime page cache
                        }
                    } catch (IOException e) {
                        // some entries aren't directories
                    }
                }
            } catch (IOException e) {
                // ct.sym warmup is best-effort
            }
        }
        long ctSymTime = System.currentTimeMillis() - ctSymStart;

        System.out.println("Classpath warmup: " + classpathTime + "ms (" + allJars.size() + " jars), ct.sym: " + ctSymTime + "ms");
    }

    public void setJdtFormatterClasspath(String classpath) {
        this.jdtFormatterClasspath = classpath;
    }

    public void setKtfmtClasspath(String classpath) {
        this.ktfmtClasspath = classpath;
    }

    public CodeStyleHelper getCodeStyleHelper() {
        if (codeStyleHelper == null) {
            synchronized (this) {
                if (codeStyleHelper == null) {
                    codeStyleHelper = new CodeStyleHelper(projectRoot, jdtFormatterClasspath, ktfmtClasspath);
                }
            }
        }
        return codeStyleHelper;
    }

    public BannedDependencyChecker getBannedDependencyChecker() {
        if (bannedDepChecker == null) {
            synchronized (this) {
                if (bannedDepChecker == null) {
                    bannedDepChecker = new BannedDependencyChecker(projectRoot);
                }
            }
        }
        return bannedDepChecker;
    }

    public void close() {
        if (codeStyleHelper != null) codeStyleHelper.close();
        for (StandardJavaFileManager fm : fileManagers.values()) {
            try { fm.close(); } catch (IOException e) { /* ignore */ }
        }
        fileManagers.clear();
    }

    public Path getProjectRoot() {
        return projectRoot;
    }

    public void clean(Path targetDir) {
        if (!Files.exists(targetDir)) {
            return;
        }
        try {
            Files.walkFileTree(targetDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new RuntimeException("Failed to clean " + targetDir, e);
        }
    }

    public void copyResources(Path resourceDir, Path outputDir) {
        copyResources(resourceDir, outputDir, List.of(), List.of());
    }

    public void copyResources(Path resourceDir, Path outputDir, List<String> includes, List<String> excludes) {
        copyTree(resourceDir, outputDir, null, includes, excludes);
    }

    public void copyResourcesFiltered(Path resourceDir, Path outputDir, Map<String, String> properties) {
        copyResourcesFiltered(resourceDir, outputDir, properties, List.of(), List.of());
    }

    public void copyResourcesFiltered(Path resourceDir, Path outputDir, Map<String, String> properties,
            List<String> includes, List<String> excludes) {
        copyTree(resourceDir, outputDir, properties, includes, excludes);
    }

    /**
     * Copies a resource directory, substituting {@code ${key}} and {@code @key@} in text files when
     * {@code properties} is not null, and honoring the Ant-style includes and excludes of the resource.
     */
    private void copyTree(Path resourceDir, Path outputDir, Map<String, String> properties,
            List<String> includes, List<String> excludes) {
        if (!Files.isDirectory(resourceDir)) {
            return;
        }
        List<Pattern> include = includes.stream().map(BuildRuntime::antPattern).toList();
        List<Pattern> exclude = excludes.stream().map(BuildRuntime::antPattern).toList();
        boolean selective = !include.isEmpty() || !exclude.isEmpty();
        try {
            Files.walkFileTree(resourceDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (!selective) {
                        Files.createDirectories(outputDir.resolve(resourceDir.relativize(dir)));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Path relative = resourceDir.relativize(file);
                    if (selective && !selected(relative, include, exclude)) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path target = outputDir.resolve(relative);
                    Files.createDirectories(target.getParent());
                    if (properties == null || isBinaryFile(file)) {
                        Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                    } else {
                        try {
                            String content = Files.readString(file);
                            Files.writeString(target, interpolateProperties(content, properties));
                        } catch (java.nio.charset.MalformedInputException e) {
                            Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new RuntimeException("Failed to copy resources from " + resourceDir, e);
        }
    }

    private static boolean selected(Path relative, List<Pattern> include, List<Pattern> exclude) {
        String name = relative.toString().replace(File.separatorChar, '/');
        if (!include.isEmpty() && include.stream().noneMatch(p -> p.matcher(name).matches())) {
            return false;
        }
        return exclude.stream().noneMatch(p -> p.matcher(name).matches());
    }

    /** An Ant-style pattern: {@code **} spans directories, {@code *} and {@code ?} stay within a name. */
    static Pattern antPattern(String pattern) {
        String p = pattern.trim().replace('\\', '/');
        if (p.startsWith("/")) p = p.substring(1);
        if (p.endsWith("/")) p += "**";
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c == '*') {
                if (i + 1 < p.length() && p.charAt(i + 1) == '*') {
                    i++;
                    if (i + 1 < p.length() && p.charAt(i + 1) == '/') {
                        i++;
                        regex.append("(?:.*/)?");
                    } else {
                        regex.append(".*");
                    }
                } else {
                    regex.append("[^/]*");
                }
            } else if (c == '?') {
                regex.append("[^/]");
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(regex.toString());
    }

    private volatile java.time.Instant buildStart;

    /**
     * Maven's {@code maven.build.timestamp}: the start of the build, in UTC, formatted with
     * {@code maven.build.timestamp.format} (default {@code yyyy-MM-dd'T'HH:mm:ss'Z'}). Every module of a
     * build gets the same value.
     */
    public String buildTimestamp(String format) {
        if (buildStart == null) {
            synchronized (this) {
                if (buildStart == null) buildStart = java.time.Instant.now();
            }
        }
        String pattern = format == null || format.isBlank() ? "yyyy-MM-dd'T'HH:mm:ss'Z'" : format;
        return java.time.format.DateTimeFormatter.ofPattern(pattern)
                .withZone(java.time.ZoneOffset.UTC).format(buildStart);
    }

    private boolean isBinaryFile(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (dot < 0) return false;
        return BINARY_EXTENSIONS.contains(name.substring(dot + 1).toLowerCase());
    }

    /** Substitutes {@code ${key}} and {@code @key@}; Maven's two default delimiters. Unknown keys are left as is. */
    private String interpolateProperties(String content, Map<String, String> properties) {
        if (content.indexOf("${") < 0 && content.indexOf('@') < 0) return content;
        StringBuilder sb = new StringBuilder(content.length());
        int i = 0;
        while (i < content.length()) {
            char c = content.charAt(i);
            if (c == '$' && i < content.length() - 2 && content.charAt(i + 1) == '{') {
                int end = content.indexOf('}', i + 2);
                if (end > 0) {
                    String key = content.substring(i + 2, end);
                    String value = properties.get(key);
                    if (value != null) {
                        sb.append(value);
                    } else {
                        sb.append("${").append(key).append('}');
                    }
                    i = end + 1;
                    continue;
                }
            } else if (c == '@') {
                int end = content.indexOf('@', i + 1);
                if (end > i + 1) {
                    String key = content.substring(i + 1, end);
                    String value = key.chars().anyMatch(Character::isWhitespace) ? null : properties.get(key);
                    if (value != null) {
                        sb.append(value);
                        i = end + 1;
                        continue;
                    }
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    public void compile(Path sourceDir, Path outputDir, List<String> classpath,
                        List<String> annotationProcessorPaths, boolean apCacheable,
                        List<String> compilerArgs, Path... extraSourceDirs) {
        compile(sourceDir, outputDir, null, classpath, annotationProcessorPaths, apCacheable, compilerArgs,
                extraSourceDirs);
    }

    /**
     * @param generatedSourcesDir where annotation processors write the sources they generate, like Maven does
     *        ({@code target/generated-sources/annotations}); without it javac puts them next to the classes
     */
    public void compile(Path sourceDir, Path outputDir, Path generatedSourcesDir, List<String> classpath,
                        List<String> annotationProcessorPaths, boolean apCacheable,
                        List<String> compilerArgs, Path... extraSourceDirs) {
        compile(sourceDir, outputDir, generatedSourcesDir, null, classpath, annotationProcessorPaths, apCacheable,
                compilerArgs, extraSourceDirs);
    }

    /**
     * @param moduleVersion the {@code --module-version} when the sources have a {@code module-info.java}, which
     *        is then compiled like maven-compiler-plugin does: the modules it requires on the module path, the
     *        other dependencies on the class path. Null to leave module-info.java out of the compilation.
     */
    public void compile(Path sourceDir, Path outputDir, Path generatedSourcesDir, String moduleVersion,
                        List<String> classpath, List<String> annotationProcessorPaths, boolean apCacheable,
                        List<String> compilerArgs, Path... extraSourceDirs) {
        Path moduleInfo = sourceDir.resolve("module-info.java");
        boolean modular = moduleVersion != null && Files.isRegularFile(moduleInfo);
        List<String> modulePath = List.of();
        if (modular) {
            try {
                ModulePaths.Result resolved = ModulePaths.resolve(moduleInfo, classpath);
                modulePath = resolved.modulePath();
                classpath = resolved.classpath();
            } catch (IOException e) {
                throw new RuntimeException("Failed to read " + moduleInfo, e);
            }
        }
        List<Path> sourceFiles = new ArrayList<>();
        if (Files.isDirectory(sourceDir)) {
            try (var stream = Files.walk(sourceDir)) {
                stream.filter(p -> p.toString().endsWith(".java"))
                        .filter(p -> modular || !p.getFileName().toString().equals("module-info.java"))
                        .forEach(sourceFiles::add);
            } catch (IOException e) {
                throw new RuntimeException("Failed to list sources in " + sourceDir, e);
            }
        }
        for (Path extra : extraSourceDirs) {
            if (Files.isDirectory(extra)) {
                try (var stream = Files.walk(extra)) {
                    stream.filter(p -> p.toString().endsWith(".java"))
                            .forEach(sourceFiles::add);
                } catch (IOException e) {
                    throw new RuntimeException("Failed to list sources in " + extra, e);
                }
            }
        }

        if (sourceFiles.isEmpty()) {
            return;
        }

        try {
            Files.createDirectories(outputDir);
        } catch (IOException e) {
            throw new RuntimeException("Failed to create output dir " + outputDir, e);
        }

        StandardJavaFileManager fileManager = fileManagers.computeIfAbsent(
                Thread.currentThread().getId(),
                k -> compiler.getStandardFileManager(null, null, null));

        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        Iterable<? extends JavaFileObject> compilationUnits = fileManager.getJavaFileObjectsFromPaths(
                sourceFiles.stream().map(p -> p.toAbsolutePath().normalize()).toList());

        List<String> options = new ArrayList<>();
        options.add("-d");
        options.add(outputDir.toString());

        if (!classpath.isEmpty()) {
            options.add("-classpath");
            options.add(String.join(File.pathSeparator, classpath));
        }
        if (modular) {
            if (!modulePath.isEmpty()) {
                options.add("--module-path");
                options.add(String.join(File.pathSeparator, modulePath));
            }
            options.add("--module-version");
            options.add(moduleVersion);
        }

        // Like maven-compiler-plugin: the source roots are on -sourcepath (annotation processors such as
        // Quarkus' look up the sources of a class through it to tell local classes from library ones),
        // debug info is on by default, and sources are UTF-8 unless the arguments say otherwise.
        List<String> sourceRoots = new ArrayList<>();
        // absolute, like Maven's: javac compares them with the source files in module mode
        sourceRoots.add(sourceDir.toAbsolutePath().normalize().toString());
        for (Path extra : extraSourceDirs) {
            if (Files.isDirectory(extra)) sourceRoots.add(extra.toAbsolutePath().normalize().toString());
        }
        options.add("-sourcepath");
        options.add(String.join(File.pathSeparator, sourceRoots));
        if (compilerArgs.stream().noneMatch(a -> a.equals("-g") || a.startsWith("-g:"))) {
            options.add("-g");
        }
        if (!compilerArgs.contains("-encoding")) {
            options.add("-encoding");
            options.add("UTF-8");
        }

        if (!annotationProcessorPaths.isEmpty()) {
            if (generatedSourcesDir != null) {
                try {
                    Files.createDirectories(generatedSourcesDir);
                } catch (IOException e) {
                    throw new RuntimeException("Failed to create output dir " + generatedSourcesDir, e);
                }
                options.add("-s");
                options.add(generatedSourcesDir.toString());
            }
            options.add("-processorpath");
            options.add(String.join(File.pathSeparator, annotationProcessorPaths));
        } else {
            options.add("-proc:none");
        }

        for (int i = 0; i < compilerArgs.size(); i++) {
            if ("--release".equals(compilerArgs.get(i)) && i + 1 < compilerArgs.size()) {
                String ver = compilerArgs.get(++i);
                if (jrtUnavailable) {
                    options.add("-source");
                    options.add(ver);
                    options.add("-target");
                    options.add(ver);
                } else {
                    options.add("--release");
                    options.add(ver);
                }
            } else {
                options.add(compilerArgs.get(i));
            }
        }

        if (jrtUnavailable && !platformClasspath.isEmpty()) {
            options.add("--system");
            options.add("none");
            options.add("--module-path");
            options.add(platformClasspath.get(0).getAbsolutePath());
            options.add("--add-modules");
            options.add("ALL-MODULE-PATH");
        }

        JavaFileManager taskFileManager;
        if (!annotationProcessorPaths.isEmpty()) {
            if (apCacheable) {
                String apKey = String.join(File.pathSeparator, annotationProcessorPaths);
                boolean existed = apClassLoaderCache.containsKey(apKey);
                taskFileManager = new ForwardingJavaFileManager<>(fileManager) {
                    @Override
                    public ClassLoader getClassLoader(Location location) {
                        if (location == StandardLocation.ANNOTATION_PROCESSOR_PATH) {
                            URLClassLoader cached = apClassLoaderCache.computeIfAbsent(apKey, k -> newApClassLoader(annotationProcessorPaths));
                            return unclosableClassLoader(cached);
                        }
                        return super.getClassLoader(location);
                    }
                };
                if (existed) {
                    apCacheHits.incrementAndGet();
                } else {
                    apCacheMisses.incrementAndGet();
                }
            } else {
                apNonCacheable.incrementAndGet();
                taskFileManager = new ForwardingJavaFileManager<>(fileManager) {
                    @Override
                    public ClassLoader getClassLoader(Location location) {
                        if (location == StandardLocation.ANNOTATION_PROCESSOR_PATH) {
                            return newApClassLoader(annotationProcessorPaths);
                        }
                        return super.getClassLoader(location);
                    }
                };
            }
        } else {
            taskFileManager = fileManager;
        }

        // the file manager is shared by the compilations of the thread: don't keep the module path of a previous one
        // (the source path is always given, so that it isn't kept either)
        try {
            fileManager.setLocation(StandardLocation.MODULE_PATH, null);
        } catch (IOException | UnsupportedOperationException e) {
            // no module path to reset
        }
        JavaCompiler.CompilationTask task = compiler.getTask(
                null, taskFileManager, diagnostics, options, null, compilationUnits);

        boolean success = task.call();
        if (!success) {
            StringBuilder sb = new StringBuilder("Compilation failed:\n");
            for (Diagnostic<? extends JavaFileObject> diag : diagnostics.getDiagnostics()) {
                if (diag.getKind() == Diagnostic.Kind.ERROR) {
                    sb.append("  ").append(diag).append("\n");
                }
            }
            throw new RuntimeException(sb.toString());
        }
    }

    private final ConcurrentHashMap<String, URLClassLoader> apClassLoaderCache = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger apCacheHits = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger apCacheMisses = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger apNonCacheable = new java.util.concurrent.atomic.AtomicInteger();

    public String apCacheStats() {
        return "AP classloader cache: " + apCacheHits.get() + " hits, "
                + apCacheMisses.get() + " misses, "
                + apNonCacheable.get() + " non-cacheable, "
                + apClassLoaderCache.size() + " distinct keys";
    }

    private static URLClassLoader newApClassLoader(List<String> apPaths) {
        List<URL> urls = new ArrayList<>();
        for (String jar : apPaths) {
            try {
                urls.add(new File(jar).toURI().toURL());
            } catch (Exception e) {
                // skip
            }
        }
        return new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader());
    }

    // javac closes the classloader returned by getClassLoader(ANNOTATION_PROCESSOR_PATH)
    // after each compilation task. Wrapping prevents it from closing the cached instance.
    private static URLClassLoader unclosableClassLoader(URLClassLoader delegate) {
        return new URLClassLoader(delegate.getURLs(), delegate.getParent()) {
            @Override public void close() { }
            @Override public Class<?> loadClass(String name) throws ClassNotFoundException { return delegate.loadClass(name); }
            @Override public URL getResource(String name) { return delegate.getResource(name); }
            @Override public Enumeration<URL> getResources(String name) throws IOException { return delegate.getResources(name); }
            @Override public InputStream getResourceAsStream(String name) { return delegate.getResourceAsStream(name); }
        };
    }

    private volatile boolean fastKotlin;

    public void setFastKotlin(boolean enabled) {
        this.fastKotlin = enabled;
    }

    public void warmupKotlin() {
        long start = System.currentTimeMillis();
        if (fastKotlin) {
            jitWarmupKotlinCompiler();
        }
        long elapsed = System.currentTimeMillis() - start;
        System.out.println("Kotlin compiler warmup: " + elapsed + "ms"
                + (fastKotlin ? " (fast-kotlin: JIT warmup)" : ""));
    }

    private void jitWarmupKotlinCompiler() {
        try {
            Path tmpDir = Files.createTempDirectory("kotlin-jit-warmup");
            try {
                Path warmupKt = tmpDir.resolve("Warmup.kt");
                Files.writeString(warmupKt, WARMUP_SOURCE);
                Path outDir = tmpDir.resolve("out");
                Files.createDirectories(outDir);
                for (int i = 0; i < 3; i++) {
                    new org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(
                            new PrintStream(java.io.OutputStream.nullOutputStream()),
                            new String[]{"-d", outDir.toString(), "-no-stdlib",
                                    "-jvm-target", "21", warmupKt.toString()});
                }
            } finally {
                try (var walk = Files.walk(tmpDir)) {
                    walk.sorted(java.util.Comparator.reverseOrder())
                            .forEach(p -> { try { Files.delete(p); } catch (IOException ignored) {} });
                }
            }
        } catch (IOException e) {
            System.err.println("Kotlin JIT warmup failed: " + e.getMessage());
        }
    }

    private static final String WARMUP_SOURCE = """
            annotation class Ann
            interface Base<T> { fun process(value: T): T }
            @Ann class Impl : Base<String> {
                override fun process(value: String): String = value.uppercase()
                fun <R> transform(input: String, fn: (String) -> R): R = fn(process(input))
                val lazy: String by lazy { "hello" }
                companion object { fun create(): Impl = Impl() }
            }
            inline fun <reified T> checkType(value: Any): Boolean = value is T
            fun String.ext(): Int = this.length
            data class Record(val name: String, val value: Int)
            sealed class Result { data class Ok(val v: String) : Result(); data class Err(val e: String) : Result() }
            fun use(r: Result) = when (r) { is Result.Ok -> r.v; is Result.Err -> r.e }
            """;

    public void compileKotlin(Path kotlinSourceDir, Path javaSourceDir, Path outputDir,
            List<String> classpath, Path... extraJavaSourceRoots) {
        compileKotlin(kotlinSourceDir, javaSourceDir, outputDir, classpath,
                List.of(), List.of(), List.of(), extraJavaSourceRoots);
    }

    public void compileKotlin(Path kotlinSourceDir, Path javaSourceDir, Path outputDir,
            List<String> classpath, List<String> compilerPlugins, List<String> pluginOptions,
            List<String> languageArgs, Path... extraJavaSourceRoots) {
        if (!Files.isDirectory(kotlinSourceDir)) return;

        List<Path> kotlinFiles;
        try (var stream = Files.walk(kotlinSourceDir)) {
            kotlinFiles = stream.filter(p -> p.toString().endsWith(".kt")).toList();
        } catch (IOException e) {
            throw new RuntimeException("Failed to list Kotlin sources in " + kotlinSourceDir, e);
        }
        if (kotlinFiles.isEmpty()) return;

        try {
            Files.createDirectories(outputDir);
        } catch (IOException e) {
            throw new RuntimeException("Failed to create output dir " + outputDir, e);
        }

        List<String> args = buildKotlinArgs(kotlinFiles, javaSourceDir, outputDir, classpath,
                kotlinSourceDir, compilerPlugins, pluginOptions, languageArgs, extraJavaSourceRoots);

        compileKotlinClassic(args);
    }

    private static final java.util.regex.Pattern KOTLIN_PLUGIN_JAR =
            java.util.regex.Pattern.compile("^(kotlin-.*-compiler-plugin.*?)-(\\d+\\.\\d+\\.\\d+)(?:-.+)?\\.jar$");

    /**
     * Kotlin compiler plugins use the compiler's internal APIs, so a plugin built for another Kotlin version
     * than the embedded compiler typically fails with an opaque NoSuchMethodError. Returns a warning if the
     * plugin's version (from its file name) differs from the compiler's, null otherwise.
     */
    public static String kotlinPluginMismatch(String pluginJarName, String compilerVersion) {
        var m = KOTLIN_PLUGIN_JAR.matcher(pluginJarName);
        if (!m.matches() || compilerVersion == null) {
            return null;
        }
        String compiler = compilerVersion.replaceFirst("^(\\d+\\.\\d+\\.\\d+).*$", "$1");
        if (m.group(2).equals(compiler)) {
            return null;
        }
        return "Kotlin compiler plugin " + pluginJarName + " is for Kotlin " + m.group(2)
                + " but qraven embeds the Kotlin " + compilerVersion + " compiler; this typically fails with a"
                + " NoSuchMethodError in the plugin. Qraven needs to be updated to Kotlin " + m.group(2) + ".";
    }

    /**
     * The language and API version to compile Kotlin with. The embedded compiler defaults to its own newest
     * language version, which can reject code the project's Kotlin accepts (a newer compiler is stricter about,
     * for instance, missing annotation classes), so compile with the version the project builds with: the
     * kotlin-maven-plugin's {@code languageVersion} and {@code apiVersion} if set, else the major and minor of its
     * version. Nothing is passed when that version isn't one this compiler supports.
     */
    public static List<String> kotlinLanguageArgs(String projectVersion, String languageVersion, String apiVersion) {
        org.jetbrains.kotlin.config.LanguageVersion language = null;
        if (languageVersion != null && !languageVersion.isBlank()) {
            language = org.jetbrains.kotlin.config.LanguageVersion.fromVersionString(languageVersion.trim());
        } else if (projectVersion != null && !projectVersion.isBlank()) {
            language = org.jetbrains.kotlin.config.LanguageVersion.Companion.fromFullVersionString(projectVersion.trim());
        }
        if (language == null || language.isUnsupported()) return List.of();
        org.jetbrains.kotlin.config.LanguageVersion api = language;
        if (apiVersion != null && !apiVersion.isBlank()) {
            api = org.jetbrains.kotlin.config.LanguageVersion.fromVersionString(apiVersion.trim());
        }
        List<String> args = new ArrayList<>(List.of("-language-version", language.getVersionString()));
        if (api != null && !api.isUnsupported()) {
            args.add("-api-version");
            args.add(api.getVersionString());
        }
        return args;
    }

    private List<String> buildKotlinArgs(List<Path> kotlinFiles, Path javaSourceDir, Path outputDir,
            List<String> classpath, Path kotlinSourceDir,
            List<String> compilerPlugins, List<String> pluginOptions, List<String> languageArgs,
            Path[] extraJavaSourceRoots) {
        List<String> args = new ArrayList<>();
        args.add("-d");
        args.add(outputDir.toString());
        args.add("-no-stdlib");
        args.addAll(languageArgs);
        args.add("-jvm-target");
        args.add("21");

        String cp = String.join(File.pathSeparator, classpath);
        if (!cp.isEmpty()) {
            args.add("-classpath");
            args.add(cp);
        }

        for (String pluginJar : compilerPlugins) {
            String resolved = pluginJar.startsWith("$HOME/")
                    ? System.getProperty("user.home") + pluginJar.substring(5) : pluginJar;
            if (Files.exists(Path.of(resolved))) {
                String mismatch = kotlinPluginMismatch(Path.of(resolved).getFileName().toString(),
                        org.jetbrains.kotlin.config.KotlinCompilerVersion.VERSION);
                if (mismatch != null) {
                    System.err.println("WARNING: " + mismatch);
                }
                args.add("-Xplugin=" + resolved);
            } else {
                System.err.println("WARNING: Kotlin compiler plugin JAR not found: " + resolved);
            }
        }
        for (String option : pluginOptions) {
            args.add("-P");
            args.add("plugin:" + option);
        }

        List<String> javaRoots = new ArrayList<>();
        if (Files.isDirectory(javaSourceDir)) {
            javaRoots.add(javaSourceDir.toString());
        }
        javaRoots.add(kotlinSourceDir.toString());
        for (Path extra : extraJavaSourceRoots) {
            if (extra != null && Files.isDirectory(extra)) {
                javaRoots.add(extra.toString());
            }
        }
        args.add("-Xjava-source-roots=" + String.join(",", javaRoots));

        for (Path ktFile : kotlinFiles) {
            args.add(ktFile.toString());
        }
        return args;
    }

    private void compileKotlinClassic(List<String> args) {
        // One compiler per call: an instance keeps per-compilation state (e.g. its performance manager) that is
        // not thread safe, and modules compile in parallel. The JIT warmup is JVM-wide, not tied to an instance.
        org.jetbrains.kotlin.cli.jvm.K2JVMCompiler compiler = new org.jetbrains.kotlin.cli.jvm.K2JVMCompiler();

        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        PrintStream errStream = new PrintStream(errBuf);
        org.jetbrains.kotlin.cli.common.ExitCode exitCode =
                compiler.exec(errStream, args.toArray(new String[0]));
        if (exitCode != org.jetbrains.kotlin.cli.common.ExitCode.OK) {
            throw new RuntimeException("Kotlin compilation failed:\n" + errBuf);
        }
    }

    private String protocPath;
    private String grpcJavaPluginPath;
    private String antlrToolClasspath;
    private volatile Path mutinyPluginScript;

    private final Map<String, String> protocPaths = new ConcurrentHashMap<>();
    private final Map<String, String> grpcJavaPluginPaths = new ConcurrentHashMap<>();

    /** The protoc used by modules that don't ask for a version. */
    public void setProtocPath(String path) { this.protocPath = path; }
    /** The protoc for modules whose protobuf plugin is configured with this version. */
    public void setProtocPath(String version, String path) { protocPaths.put(version, path); }
    /** The protoc-gen-grpc-java used by modules that don't ask for a version. */
    public void setGrpcJavaPluginPath(String path) { this.grpcJavaPluginPath = path; }
    /** The protoc-gen-grpc-java for modules whose protobuf plugin is configured with this version. */
    public void setGrpcJavaPluginPath(String version, String path) { grpcJavaPluginPaths.put(version, path); }
    public void setAntlrToolClasspath(String classpath) { this.antlrToolClasspath = classpath; }

    public void compileProtobuf(Path protoSourceDir, Path outputDir,
                                boolean useGrpc, boolean useMutiny, List<String> classpath) {
        compileProtobuf(protoSourceDir, outputDir, useGrpc, useMutiny, classpath, null, null);
    }

    /**
     * Compiles the .proto files with the protoc and protoc-gen-grpc-java of the given versions, which are the
     * ones the module's protobuf plugin is configured with (the generated code only works with a matching
     * protobuf runtime); the default ones are used for a version that is null or wasn't resolved.
     */
    public void compileProtobuf(Path protoSourceDir, Path outputDir,
                                boolean useGrpc, boolean useMutiny, List<String> classpath,
                                String protocVersion, String grpcPluginVersion) {
        String protocPath = protocVersion != null && protocPaths.containsKey(protocVersion)
                ? protocPaths.get(protocVersion) : this.protocPath;
        String grpcJavaPluginPath = grpcPluginVersion != null && grpcJavaPluginPaths.containsKey(grpcPluginVersion)
                ? grpcJavaPluginPaths.get(grpcPluginVersion) : this.grpcJavaPluginPath;
        if (protocPath == null) {
            throw new RuntimeException("protoc binary path not set — cannot compile .proto files");
        }

        List<Path> protoFiles;
        try (var stream = Files.walk(protoSourceDir)) {
            protoFiles = stream.filter(p -> p.toString().endsWith(".proto")).toList();
        } catch (IOException e) {
            throw new RuntimeException("Failed to list .proto files in " + protoSourceDir, e);
        }
        if (protoFiles.isEmpty()) return;

        Path javaOut = outputDir.resolve("java");
        try {
            Files.createDirectories(javaOut);
        } catch (IOException e) {
            throw new RuntimeException("Failed to create protobuf output dir " + javaOut, e);
        }

        new File(protocPath).setExecutable(true);

        List<String> cmd = new ArrayList<>();
        cmd.add(protocPath);
        cmd.add("--java_out=" + javaOut);
        cmd.add("-I" + protoSourceDir);

        if (useGrpc && grpcJavaPluginPath != null) {
            new File(grpcJavaPluginPath).setExecutable(true);
            Path grpcOut = outputDir.resolve("grpc-java");
            try { Files.createDirectories(grpcOut); } catch (IOException e) {
                throw new RuntimeException("Failed to create grpc output dir", e);
            }
            cmd.add("--plugin=protoc-gen-grpc-java=" + grpcJavaPluginPath);
            cmd.add("--grpc-java_out=" + grpcOut);
        }

        if (useMutiny) {
            Path mutinyOut = outputDir.resolve("quarkus-grpc");
            try { Files.createDirectories(mutinyOut); } catch (IOException e) {
                throw new RuntimeException("Failed to create mutiny output dir", e);
            }
            Path script = getOrCreateMutinyPluginScript(classpath);
            cmd.add("--plugin=protoc-gen-quarkus-grpc=" + script);
            cmd.add("--quarkus-grpc_out=" + mutinyOut);
        }

        for (Path protoFile : protoFiles) {
            cmd.add(protoFile.toString());
        }

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process process = pb.start();
            String output = new String(process.getInputStream().readAllBytes());
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new RuntimeException("protoc failed (exit " + exitCode + "):\n" + output);
            }
        } catch (IOException | InterruptedException e) {
            throw new RuntimeException("Failed to run protoc", e);
        }
    }

    public void compileAntlr(Path antlrSourceDir, Path outputDir, boolean visitor) {
        if (antlrToolClasspath == null) {
            throw new RuntimeException("ANTLR4 tool classpath not set — cannot compile .g4 files");
        }

        List<Path> grammarFiles;
        try (var stream = Files.walk(antlrSourceDir)) {
            grammarFiles = stream.filter(p -> p.toString().endsWith(".g4")).toList();
        } catch (IOException e) {
            throw new RuntimeException("Failed to list .g4 files in " + antlrSourceDir, e);
        }
        if (grammarFiles.isEmpty()) return;

        Map<Path, List<Path>> byDir = new java.util.LinkedHashMap<>();
        for (Path g4 : grammarFiles) {
            byDir.computeIfAbsent(g4.getParent(), k -> new ArrayList<>()).add(g4);
        }

        String javaExe = Path.of(System.getProperty("java.home"), "bin", "java").toString();

        for (var entry : byDir.entrySet()) {
            Path dir = entry.getKey();
            List<Path> files = entry.getValue();

            Path relDir = antlrSourceDir.relativize(dir);
            String pkg = relDir.toString().replace(File.separatorChar, '.');

            Path outDir = outputDir.resolve(relDir);
            try {
                Files.createDirectories(outDir);
            } catch (IOException e) {
                throw new RuntimeException("Failed to create ANTLR output dir " + outDir, e);
            }

            List<String> cmd = new ArrayList<>();
            cmd.add(javaExe);
            cmd.add("-cp");
            cmd.add(antlrToolClasspath);
            cmd.add("org.antlr.v4.Tool");
            if (visitor) {
                cmd.add("-visitor");
            }
            cmd.add("-o");
            cmd.add(outDir.toString());
            cmd.add("-package");
            cmd.add(pkg);
            for (Path f : files) {
                cmd.add(f.toString());
            }

            try {
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.redirectErrorStream(true);
                Process process = pb.start();
                String output = new String(process.getInputStream().readAllBytes());
                int exitCode = process.waitFor();
                if (exitCode != 0) {
                    throw new RuntimeException("ANTLR4 failed (exit " + exitCode + "):\n" + output);
                }
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException("Failed to run ANTLR4 tool", e);
            }
        }
    }

    private Path getOrCreateMutinyPluginScript(List<String> classpath) {
        if (mutinyPluginScript != null) return mutinyPluginScript;
        synchronized (this) {
            if (mutinyPluginScript != null) return mutinyPluginScript;
            Path m2 = Path.of(System.getProperty("user.home"), ".m2", "repository");
            mutinyPluginScript = createMutinyPluginScript(m2, classpath);
            return mutinyPluginScript;
        }
    }

    /**
     * Writes the protoc wrapper script for the Mutiny gRPC plugin found in the given local Maven
     * repository. Throws if the plugin cannot be found, since protoc would otherwise silently
     * skip generating the Mutiny classes.
     */
    public static Path createMutinyPluginScript(Path m2, List<String> classpath) {
        Path pluginBase = m2.resolve("io/quarkus/quarkus-grpc-protoc-plugin");
        Path versionDir = highestVersionDir(pluginBase);
        if (versionDir == null) {
            throw new RuntimeException("Mutiny gRPC generation requested but no quarkus-grpc-protoc-plugin "
                    + "version found in " + pluginBase);
        }
        String ver = versionDir.getFileName().toString();
        Path shadedJar = versionDir.resolve("quarkus-grpc-protoc-plugin-" + ver + "-shaded.jar");
        Path pluginJar = Files.exists(shadedJar) ? shadedJar
                : versionDir.resolve("quarkus-grpc-protoc-plugin-" + ver + ".jar");
        if (!Files.exists(pluginJar)) {
            throw new RuntimeException("Mutiny gRPC generation requested but plugin jar not found: " + pluginJar);
        }

        List<String> pluginCp = new ArrayList<>();
        pluginCp.add(pluginJar.toString());

        if (!pluginJar.equals(shadedJar)) {
            Path jv = highestVersionDir(m2.resolve("com/salesforce/servicelibs/jprotoc"));
            if (jv != null) {
                Path jjar = jv.resolve("jprotoc-" + jv.getFileName() + ".jar");
                if (Files.exists(jjar)) pluginCp.add(jjar.toString());
            }

            for (String cp : classpath) {
                if (cp.contains("protobuf-java") && !cp.contains("util")) {
                    pluginCp.add(cp);
                }
                if (cp.contains("smallrye-common-annotation")) {
                    pluginCp.add(cp);
                }
                if (cp.contains("guava")) {
                    pluginCp.add(cp);
                }
            }
        }

        try {
            Path script = Files.createTempFile("protoc-gen-quarkus-grpc", ".sh");
            script.toFile().deleteOnExit();
            Path java = Path.of(System.getProperty("java.home"), "bin", "java");
            Files.writeString(script,
                    "#!/bin/sh\nexec " + shellQuote(java.toString()) + " -cp "
                            + shellQuote(String.join(":", pluginCp))
                            + " io.quarkus.grpc.protoc.plugin.MutinyGrpcGenerator\n");
            script.toFile().setExecutable(true);
            return script;
        } catch (IOException e) {
            throw new RuntimeException("Failed to write Mutiny gRPC plugin script", e);
        }
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** Highest version subdirectory of dir (numeric-aware comparison), or null if none. */
    private static Path highestVersionDir(Path dir) {
        if (!Files.isDirectory(dir)) return null;
        try (var versions = Files.list(dir)) {
            return versions.filter(Files::isDirectory)
                    .max((x, y) -> compareVersions(x.getFileName().toString(), y.getFileName().toString()))
                    .orElse(null);
        } catch (IOException e) {
            throw new RuntimeException("Failed to list " + dir, e);
        }
    }

    private static int compareVersions(String a, String b) {
        String[] x = a.split("[.\\-]");
        String[] y = b.split("[.\\-]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            if (i >= x.length) return isNumeric(y[i]) ? -1 : 1;
            if (i >= y.length) return isNumeric(x[i]) ? 1 : -1;
            boolean nx = isNumeric(x[i]), ny = isNumeric(y[i]);
            int c;
            if (nx && ny) {
                c = new java.math.BigInteger(x[i]).compareTo(new java.math.BigInteger(y[i]));
            } else if (nx != ny) {
                c = nx ? 1 : -1; // a number beats a qualifier, so 1.0-1 > 1.0-beta
            } else {
                c = x[i].compareToIgnoreCase(y[i]);
            }
            if (c != 0) return c;
        }
        return 0;
    }

    private static boolean isNumeric(String s) {
        return !s.isEmpty() && s.chars().allMatch(Character::isDigit);
    }

    public void generateJandexIndex(Path classesDir) {
        if (!Files.isDirectory(classesDir)) return;
        try {
            Indexer indexer = new Indexer();
            try (var stream = Files.walk(classesDir)) {
                List<Path> classFiles = stream
                        .filter(p -> p.toString().endsWith(".class"))
                        .toList();
                for (Path classFile : classFiles) {
                    try (InputStream is = Files.newInputStream(classFile)) {
                        indexer.index(is);
                    }
                }
            }
            Index index = indexer.complete();
            Path indexFile = classesDir.resolve("META-INF").resolve("jandex.idx");
            Files.createDirectories(indexFile.getParent());
            try (OutputStream os = Files.newOutputStream(indexFile)) {
                new IndexWriter(os).write(index);
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to generate Jandex index in " + classesDir, e);
        }
    }

    public void createJar(Path classesDir, Path jarFile) {
        createJar(classesDir, jarFile, Map.of());
    }

    public void createJar(Path classesDir, Path jarFile, Map<String, String> manifestEntries) {
        createJar(classesDir, jarFile, manifestEntries, null);
    }

    /** The Maven coordinates and POM of a module, written under {@code META-INF/maven/} like Maven does. */
    public record MavenDescriptor(String groupId, String artifactId, String version, Path pomFile) {}

    public void createJar(Path classesDir, Path jarFile, Map<String, String> manifestEntries,
                          MavenDescriptor descriptor) {
        if (!Files.isDirectory(classesDir)) {
            return;
        }

        try {
            Files.createDirectories(jarFile.getParent());
            Manifest manifest = new Manifest();
            manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
            for (Map.Entry<String, String> entry : manifestEntries.entrySet()) {
                manifest.getMainAttributes().putValue(entry.getKey(), entry.getValue());
            }

            // Same layout as Maven: META-INF/ and the manifest first, then all directory
            // entries (parents before children), then the files, each group sorted and each
            // entry written once. Consumers such as ShrinkWrap discover package contents by
            // listing directory entries.
            Set<String> dirs = new TreeSet<>();
            Map<String, Path> files = new TreeMap<>();
            Map<String, byte[]> generated = new TreeMap<>();
            try (var walk = Files.walk(classesDir)) {
                for (Path p : (Iterable<Path>) walk::iterator) {
                    if (p.equals(classesDir)) {
                        continue;
                    }
                    String name = classesDir.relativize(p).toString().replace('\\', '/');
                    if (Files.isDirectory(p)) {
                        dirs.add(name + "/");
                    } else {
                        files.put(name, p);
                    }
                }
            }
            if (descriptor != null) {
                String base = "META-INF/maven/" + descriptor.groupId() + "/" + descriptor.artifactId() + "/";
                dirs.add("META-INF/maven/");
                dirs.add("META-INF/maven/" + descriptor.groupId() + "/");
                dirs.add(base);
                if (descriptor.pomFile() != null && Files.isRegularFile(descriptor.pomFile())) {
                    files.put(base + "pom.xml", descriptor.pomFile());
                }
                generated.put(base + "pom.properties", ("artifactId=" + descriptor.artifactId() + "\n"
                        + "groupId=" + descriptor.groupId() + "\n"
                        + "version=" + descriptor.version() + "\n").getBytes(StandardCharsets.UTF_8));
            }
            dirs.remove("META-INF/");
            files.remove("META-INF/MANIFEST.MF");
            Set<String> names = new TreeSet<>(files.keySet());
            names.addAll(generated.keySet());

            try (OutputStream fos = Files.newOutputStream(jarFile);
                 JarOutputStream jos = new JarOutputStream(fos)) {
                jos.putNextEntry(new JarEntry("META-INF/"));
                jos.closeEntry();
                jos.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
                manifest.write(jos);
                jos.closeEntry();
                for (String dir : dirs) {
                    jos.putNextEntry(new JarEntry(dir));
                    jos.closeEntry();
                }
                for (String name : names) {
                    jos.putNextEntry(new JarEntry(name));
                    byte[] content = generated.get(name);
                    if (content != null) {
                        jos.write(content);
                    } else {
                        Files.copy(files.get(name), jos);
                    }
                    jos.closeEntry();
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to create JAR " + jarFile, e);
        }
    }

    public void install(Path jarFile, Path pomFile, String groupId, String artifactId,
                        String version, String packaging) {
        Path localRepo = Path.of(System.getProperty("user.home"), ".m2", "repository");
        Path artifactDir = localRepo
                .resolve(groupId.replace('.', '/'))
                .resolve(artifactId)
                .resolve(version);

        try {
            Files.createDirectories(artifactDir);

            Files.copy(pomFile, artifactDir.resolve(artifactId + "-" + version + ".pom"),
                    StandardCopyOption.REPLACE_EXISTING);

            if (jarFile != null && Files.exists(jarFile)) {
                Files.copy(jarFile, artifactDir.resolve(artifactId + "-" + version + ".jar"),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to install " + groupId + ":" + artifactId + ":" + version, e);
        }
    }

    /** Installs a file next to the module's POM as {@code <artifactId>-<version>.<extension>}. */
    public void installAttached(Path file, String groupId, String artifactId,
                                String version, String extension) {
        Path artifactDir = Path.of(System.getProperty("user.home"), ".m2", "repository")
                .resolve(groupId.replace('.', '/'))
                .resolve(artifactId)
                .resolve(version);
        try {
            Files.createDirectories(artifactDir);
            Files.copy(file, artifactDir.resolve(artifactId + "-" + version + "." + extension),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new RuntimeException("Failed to install " + groupId + ":" + artifactId + ":"
                    + version + "." + extension, e);
        }
    }

    public void installClassified(Path jarFile, String groupId, String artifactId,
                                   String version, String classifier) {
        Path localRepo = Path.of(System.getProperty("user.home"), ".m2", "repository");
        Path artifactDir = localRepo
                .resolve(groupId.replace('.', '/'))
                .resolve(artifactId)
                .resolve(version);
        try {
            Files.createDirectories(artifactDir);
            Files.copy(jarFile,
                    artifactDir.resolve(artifactId + "-" + version + "-" + classifier + ".jar"),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new RuntimeException("Failed to install " + groupId + ":" + artifactId + ":"
                    + version + ":" + classifier, e);
        }
    }
}
