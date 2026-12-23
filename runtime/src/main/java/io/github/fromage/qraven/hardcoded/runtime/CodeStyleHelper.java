package io.github.fromage.qraven.hardcoded.runtime;

import io.github.fromage.qraven.hardcoded.AtomicFiles;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class CodeStyleHelper {

    private final Path projectRoot;
    private final String jdtFormatterClasspath;
    private final String ktfmtClasspath;
    private volatile FormatterState jdtFormatter;
    private volatile KtfmtState ktfmtFormatter;

    public CodeStyleHelper(Path projectRoot, String jdtFormatterClasspath, String ktfmtClasspath) {
        this.projectRoot = projectRoot;
        this.jdtFormatterClasspath = jdtFormatterClasspath;
        this.ktfmtClasspath = ktfmtClasspath;
    }

    /**
     * Replaces a user source whose content changed: the new content goes to a sibling temp file (named
     * {@code <name>NNN.tmp}, never a source extension) that is then moved over the original, so a kill or a
     * full disk can never leave a truncated source. The temp file is created now, hence the rewritten source
     * is newer than anything built before. Only called when the content differs.
     */
    private static void rewrite(Path file, String content) throws IOException {
        Path temp = AtomicFiles.tempFor(file);
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Set<PosixFilePermission> mode = Files.getPosixFilePermissions(file);
                Files.setPosixFilePermissions(temp, mode);
            } catch (UnsupportedOperationException e) {
                // not a POSIX file system: nothing to preserve
            }
            AtomicFiles.moveInto(temp, file);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    // ============== Java Formatting (Eclipse JDT) ==============

    public int formatJavaFiles(Path... sourceDirs) {
        List<Path> javaFiles = collectFiles(sourceDirs, ".java");
        if (javaFiles.isEmpty()) return 0;

        FormatterState state = getJdtFormatter();
        if (state == null) return 0; // project has no Eclipse format config: nothing to enforce

        int count = 0;
        for (Path file : javaFiles) {
            try {
                if (formatJavaFile(state, file) == Outcome.REWRITTEN) count++;
            } catch (Exception e) {
                throw failure("Java formatting failed for " + file, e);
            }
        }
        return count;
    }

    /** What happened to one file; {@code NOT_VERIFIED} files are not known to be formatted. */
    private enum Outcome { UNCHANGED, REWRITTEN, NOT_VERIFIED }

    private Outcome formatJavaFile(FormatterState state, Path file) throws Exception {
        String source = Files.readString(file, StandardCharsets.UTF_8);
        // The JDT formatter keeps per-call state in the instance and is not thread safe, while
        // modules are built in parallel and share this helper: use one formatter per thread.
        Object edit = state.formatMethod.invoke(state.formatter(), state.formatKind,
                source, 0, source.length(), 0, "\n");
        if (edit == null) {
            // JDT returns null when it cannot parse the source (e.g. syntax newer than the
            // configured compliance) and for empty files: not fatal, but never silent.
            System.err.println("WARNING: Java formatter produced no edit, file left unformatted: " + file);
            return Outcome.NOT_VERIFIED;
        }
        Object doc = state.docCtor.newInstance(source);
        state.applyMethod.invoke(edit, doc);
        String formatted = (String) state.getMethod.invoke(doc);
        if (formatted.equals(source)) return Outcome.UNCHANGED;
        rewrite(file, formatted);
        return Outcome.REWRITTEN;
    }

    private FormatterState getJdtFormatter() {
        if (jdtFormatter != null) return jdtFormatter;
        synchronized (this) {
            if (jdtFormatter != null) return jdtFormatter;
            try {
                jdtFormatter = initJdtFormatter();
            } catch (Exception e) {
                throw failure("Java formatter initialization failed", e);
            }
            return jdtFormatter;
        }
    }

    private FormatterState initJdtFormatter() throws Exception {
        Path formatConfigFile = projectRoot.resolve(
                "independent-projects/ide-config/src/main/resources/eclipse-format.xml");
        if (!Files.exists(formatConfigFile)) return null;

        // Parsed first: a config that cannot be read faithfully fails before any jar is touched.
        Map<String, String> options = parseEclipseFormatXml(formatConfigFile);

        List<URL> urls = new ArrayList<>();
        if (jdtFormatterClasspath != null && !jdtFormatterClasspath.isBlank()) {
            for (String path : jdtFormatterClasspath.split(java.io.File.pathSeparator)) {
                Path jar = Path.of(path);
                if (Files.exists(jar)) {
                    urls.add(jar.toUri().toURL());
                }
            }
        }
        if (urls.size() < 4) {
            throw new IllegalStateException("Eclipse JDT formatter jars not found: no (usable) formatter classpath was resolved (found " + urls.size()
                    + " of the 4 required jars)");
        }

        URLClassLoader cl = newClassLoader(urls.toArray(new URL[0]));
        try {
            return buildJdtState(cl, formatConfigFile, options);
        } catch (Throwable t) {
            // the loader holds the jars open and nothing else will ever close it
            closeAfterFailure(cl, t);
            throw t;
        }
    }

    private FormatterState buildJdtState(URLClassLoader cl, Path formatConfigFile, Map<String, String> options)
            throws Exception {
        options.putIfAbsent("org.eclipse.jdt.core.compiler.source", "17");
        options.putIfAbsent("org.eclipse.jdt.core.compiler.compliance", "17");
        options.putIfAbsent("org.eclipse.jdt.core.compiler.codegen.targetPlatform", "17");

        Class<?> toolFactoryClass = cl.loadClass("org.eclipse.jdt.core.ToolFactory");
        Method createFormatter = toolFactoryClass.getMethod("createCodeFormatter", Map.class);
        Object formatter = createFormatter.invoke(null, options); // fail early on a bad config
        if (formatter == null) {
            throw new IllegalStateException("Eclipse JDT could not create a code formatter from " + formatConfigFile);
        }

        Class<?> codeFormatterClass = cl.loadClass("org.eclipse.jdt.core.formatter.CodeFormatter");
        int kind = codeFormatterClass.getField("K_COMPILATION_UNIT").getInt(null);
        try {
            kind |= codeFormatterClass.getField("F_INCLUDE_COMMENTS").getInt(null);
        } catch (NoSuchFieldException e) {
            // older JDT version
        }
        Method formatMethod = codeFormatterClass.getMethod("format",
                int.class, String.class, int.class, int.class, int.class, String.class);

        Class<?> documentClass = cl.loadClass("org.eclipse.jface.text.Document");
        Constructor<?> docCtor = documentClass.getConstructor(String.class);
        Class<?> iDocumentClass = cl.loadClass("org.eclipse.jface.text.IDocument");
        Class<?> textEditClass = cl.loadClass("org.eclipse.text.edits.TextEdit");
        Method applyMethod = textEditClass.getMethod("apply", iDocumentClass);
        Method getMethod = documentClass.getMethod("get");

        ThreadLocal<Object> perThread = ThreadLocal.withInitial(() -> {
            try {
                return createFormatter.invoke(null, options);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Could not create an Eclipse JDT code formatter", e);
            }
        });
        return new FormatterState(cl, perThread, formatMethod, kind, docCtor, applyMethod, getMethod);
    }

    private static final Pattern SETTING = Pattern.compile("<setting\\s+id=\"([^\"]+)\"\\s+value=\"([^\"]*)\"/>");

    /**
     * Reads the settings of an Eclipse formatter profile with a regex (no XML parser). The regex only knows
     * one exact spelling of a {@code <setting>} element, so every {@code <setting} tag of the file must have
     * been matched: otherwise a reformatted file (other attribute order, an entity, {@code " />"}) would
     * silently lose settings and the sources would be formatted with different options.
     */
    static Map<String, String> parseEclipseFormatXml(Path xmlFile) throws IOException {
        Map<String, String> options = new HashMap<>();
        String xml = Files.readString(xmlFile, StandardCharsets.UTF_8);
        Matcher matcher = SETTING.matcher(xml);
        int matched = 0;
        while (matcher.find()) {
            matched++;
            options.put(matcher.group(1), matcher.group(2));
        }
        int tags = xml.split("<setting\\b", -1).length - 1;
        if (matched != tags) {
            throw new IllegalStateException("Eclipse formatter config " + xmlFile + " has " + tags
                    + " <setting> tags but only " + matched + " could be read (expected exactly <setting id=\"...\" value=\"...\"/>): "
                    + "refusing to format with a partial configuration");
        }
        return options;
    }

    private record FormatterState(URLClassLoader classLoader, ThreadLocal<Object> formatters,
            Method formatMethod, int formatKind,
            Constructor<?> docCtor, Method applyMethod, Method getMethod) {
        Object formatter() {
            return formatters.get();
        }
    }

    // ============== Import Sorting ==============

    private static final String[] IMPORT_GROUPS = {"java.", "javax.", "jakarta.", "org.", "com."};

    public int sortImports(Path... sourceDirs) {
        List<Path> javaFiles = collectFiles(sourceDirs, ".java");
        if (javaFiles.isEmpty()) return 0;

        int count = 0;
        for (Path file : javaFiles) {
            try {
                if (sortFileImports(file)) count++;
            } catch (Exception e) {
                throw failure("Import sorting failed for " + file, e);
            }
        }
        return count;
    }

    private boolean sortFileImports(Path file) throws IOException {
        String content = Files.readString(file, StandardCharsets.UTF_8);
        String[] lines = content.split("\n", -1);

        int firstImport = -1;
        int lastImport = -1;
        List<String> regularImports = new ArrayList<>();
        List<String> staticImports = new ArrayList<>();
        boolean inBlockComment = false;

        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();

            if (inBlockComment) {
                if (trimmed.contains("*/")) {
                    inBlockComment = false;
                }
                continue;
            }

            if (trimmed.startsWith("/*")) {
                if (firstImport >= 0) {
                    break;
                }
                if (!trimmed.contains("*/")) {
                    inBlockComment = true;
                }
                continue;
            }

            if (trimmed.startsWith("import static ") && trimmed.endsWith(";")) {
                if (firstImport < 0) firstImport = i;
                lastImport = i;
                staticImports.add(trimmed);
            } else if (trimmed.startsWith("import ") && trimmed.endsWith(";")) {
                if (firstImport < 0) firstImport = i;
                lastImport = i;
                regularImports.add(trimmed);
            } else if (firstImport >= 0) {
                if (!trimmed.isEmpty()) {
                    break;
                }
            }
        }

        if (firstImport < 0) return false;

        Map<String, List<String>> groups = new LinkedHashMap<>();
        for (String g : IMPORT_GROUPS) {
            groups.put(g, new ArrayList<>());
        }
        groups.put("", new ArrayList<>());

        for (String imp : regularImports) {
            String pkg = imp.substring("import ".length(), imp.length() - 1).trim();
            String matchedGroup = "";
            for (String g : IMPORT_GROUPS) {
                if (pkg.startsWith(g)) {
                    matchedGroup = g;
                    break;
                }
            }
            groups.get(matchedGroup).add(imp);
        }

        java.util.Comparator<String> regularComparator = (a, b) -> {
            return extractImportPath(a).compareTo(extractImportPath(b));
        };
        java.util.Comparator<String> staticComparator = (a, b) -> {
            String pa = extractImportPath(a);
            String pb = extractImportPath(b);
            int lastDotA = pa.lastIndexOf('.');
            int lastDotB = pb.lastIndexOf('.');
            String containerA = lastDotA >= 0 ? pa.substring(0, lastDotA) : "";
            String containerB = lastDotB >= 0 ? pb.substring(0, lastDotB) : "";
            int cmp = containerA.compareTo(containerB);
            if (cmp != 0) return cmp;
            String memberA = lastDotA >= 0 ? pa.substring(lastDotA + 1) : pa;
            String memberB = lastDotB >= 0 ? pb.substring(lastDotB + 1) : pb;
            return memberA.compareTo(memberB);
        };
        for (List<String> group : groups.values()) {
            group.sort(regularComparator);
        }
        staticImports.sort(staticComparator);

        StringBuilder newImports = new StringBuilder();
        boolean first = true;
        // Static imports come first (impsort staticAfter=false default)
        if (!staticImports.isEmpty()) {
            first = false;
            for (String imp : staticImports) {
                newImports.append(imp).append("\n");
            }
        }
        for (String g : IMPORT_GROUPS) {
            List<String> group = groups.get(g);
            if (!group.isEmpty()) {
                if (!first) newImports.append("\n");
                first = false;
                for (String imp : group) {
                    newImports.append(imp).append("\n");
                }
            }
        }
        List<String> otherGroup = groups.get("");
        if (!otherGroup.isEmpty()) {
            if (!first) newImports.append("\n");
            for (String imp : otherGroup) {
                newImports.append(imp).append("\n");
            }
        }

        StringBuilder result = new StringBuilder();
        for (int i = 0; i < firstImport; i++) {
            result.append(lines[i]).append("\n");
        }
        result.append(newImports);
        for (int i = lastImport + 1; i < lines.length; i++) {
            result.append(lines[i]);
            if (i < lines.length - 1) result.append("\n");
        }

        String newContent = result.toString();
        if (!content.endsWith("\n") && newContent.endsWith("\n")) {
            newContent = newContent.substring(0, newContent.length() - 1);
        }
        if (!newContent.equals(content)) {
            rewrite(file, newContent);
            return true;
        }
        return false;
    }

    private static String extractImportPath(String importStatement) {
        String s = importStatement.trim();
        if (s.startsWith("import static ")) {
            s = s.substring("import static ".length());
        } else if (s.startsWith("import ")) {
            s = s.substring("import ".length());
        }
        if (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1);
        }
        return s.trim();
    }

    // ============== Kotlin Formatting (ktfmt) ==============

    public int formatKotlinFiles(Path... sourceDirs) {
        List<Path> ktFiles = collectFiles(sourceDirs, ".kt");
        if (ktFiles.isEmpty()) return 0;

        KtfmtState state = getKtfmtFormatter();

        int count = 0;
        for (Path file : ktFiles) {
            try {
                if (formatKotlinFile(state, file)) count++;
            } catch (Exception e) {
                throw failure("Kotlin formatting failed for " + file, e);
            }
        }
        return count;
    }

    private boolean formatKotlinFile(KtfmtState state, Path file) throws Exception {
        String source = Files.readString(file, StandardCharsets.UTF_8);
        String formatted = (String) state.formatMethod.invoke(null, state.kotlinlangFormat, source);
        if (formatted.equals(source)) return false;
        rewrite(file, formatted);
        return true;
    }

    private KtfmtState getKtfmtFormatter() {
        if (ktfmtFormatter != null) return ktfmtFormatter;
        synchronized (this) {
            if (ktfmtFormatter != null) return ktfmtFormatter;
            try {
                ktfmtFormatter = initKtfmt();
            } catch (Exception e) {
                throw failure("ktfmt initialization failed", e);
            }
            return ktfmtFormatter;
        }
    }

    private KtfmtState initKtfmt() throws Exception {
        List<URL> urls = new ArrayList<>();
        if (ktfmtClasspath != null && !ktfmtClasspath.isBlank()) {
            for (String path : ktfmtClasspath.split(java.io.File.pathSeparator)) {
                Path jar = Path.of(path);
                if (Files.exists(jar)) {
                    urls.add(jar.toUri().toURL());
                }
            }
        }

        if (urls.isEmpty()) {
            throw new IllegalStateException("ktfmt jars not found: no (usable) ktfmt classpath was resolved");
        }

        // Isolated from the build's own classpath: ktfmt embeds its own Kotlin compiler, which must not
        // be mixed with the (different) Kotlin compiler that qraven-runtime ships.
        URLClassLoader cl = newClassLoader(urls.toArray(new URL[0]));
        try {
            Class<?> formatterClass = cl.loadClass("com.facebook.ktfmt.format.Formatter");
            Class<?> formattingOptionsClass = cl.loadClass("com.facebook.ktfmt.format.FormattingOptions");

            Field kotlinlangField = formatterClass.getField("KOTLINLANG_FORMAT");
            Object kotlinlangFormat = kotlinlangField.get(null);

            Method formatMethod = formatterClass.getMethod("format",
                    formattingOptionsClass, String.class);

            return new KtfmtState(cl, formatMethod, kotlinlangFormat);
        } catch (Throwable t) {
            closeAfterFailure(cl, t);
            throw t;
        }
    }

    private record KtfmtState(URLClassLoader classLoader, Method formatMethod,
            Object kotlinlangFormat) {
    }

    // ============== Skip cache ==============

    /** Files looked at, files skipped because the cache vouched for them, files rewritten. */
    public record FormatResult(int checked, int skipped, int rewritten) {
    }

    /**
     * A file modified less than this long ago is not recorded as formatted: a later edit within the timestamp
     * granularity of the file system could leave size and mtime unchanged and be wrongly skipped. Such a file
     * (typically one just rewritten by this very run) is simply verified again by the next build.
     */
    volatile long racyWindowMillis = 1000;

    /** The wall clock of the racy-timestamp rule above; tests replace it to be independent of the real time. */
    volatile LongSupplier clock = System::currentTimeMillis;

    /**
     * Formats the Java files under {@code sourceDir} (Eclipse JDT) and sorts their imports when asked, skipping
     * the files that {@code cacheFile} records as already processed under the current configuration. The build
     * output is the same as without cache: a file is only skipped when its size and modification time are those
     * it had when it was verified or rewritten as formatted. A null {@code cacheFile} disables the cache.
     */
    public FormatResult formatJavaFiles(Path cacheFile, boolean sortImports, Path sourceDir) {
        List<Path> javaFiles = collectFiles(new Path[] {sourceDir}, ".java");
        if (javaFiles.isEmpty()) return new FormatResult(0, 0, 0);

        FormatCache cache = FormatCache.load(cacheFile, cacheFile == null ? "" : javaCacheKey(sortImports));
        FormatterState state = null;
        boolean stateLoaded = false;
        int skipped = 0;
        int rewritten = 0;
        for (Path file : javaFiles) {
            String rel = sourceDir.relativize(file).toString();
            BasicFileAttributes before = attributes(file, "Java formatting failed for ");
            if (cache.isFormatted(rel, before)) {
                cache.keep(rel, before);
                skipped++;
                continue;
            }
            if (!stateLoaded) {
                state = getJdtFormatter(); // null: the project has no Eclipse format config
                stateLoaded = true;
            }
            try {
                boolean changed = false;
                boolean verified = true;
                if (state != null) {
                    Outcome outcome = formatJavaFile(state, file);
                    changed = outcome == Outcome.REWRITTEN;
                    verified = outcome != Outcome.NOT_VERIFIED;
                }
                if (sortImports) {
                    changed |= sortFileImports(file);
                }
                if (changed) rewritten++;
                if (verified) recordIfStable(cache, rel, file, before, changed);
            } catch (Exception e) {
                throw failure("Java formatting failed for " + file, e);
            }
        }
        cache.save();
        return new FormatResult(javaFiles.size(), skipped, rewritten);
    }

    /** The Kotlin counterpart of {@link #formatJavaFiles(Path, boolean, Path)} (ktfmt, no import sorting). */
    public FormatResult formatKotlinFiles(Path cacheFile, Path sourceDir) {
        List<Path> ktFiles = collectFiles(new Path[] {sourceDir}, ".kt");
        if (ktFiles.isEmpty()) return new FormatResult(0, 0, 0);

        FormatCache cache = FormatCache.load(cacheFile, cacheFile == null ? "" : kotlinCacheKey());
        KtfmtState state = null;
        int skipped = 0;
        int rewritten = 0;
        for (Path file : ktFiles) {
            String rel = sourceDir.relativize(file).toString();
            BasicFileAttributes before = attributes(file, "Kotlin formatting failed for ");
            if (cache.isFormatted(rel, before)) {
                cache.keep(rel, before);
                skipped++;
                continue;
            }
            if (state == null) state = getKtfmtFormatter();
            try {
                boolean changed = formatKotlinFile(state, file);
                if (changed) rewritten++;
                recordIfStable(cache, rel, file, before, changed);
            } catch (Exception e) {
                throw failure("Kotlin formatting failed for " + file, e);
            }
        }
        cache.save();
        return new FormatResult(ktFiles.size(), skipped, rewritten);
    }

    private static BasicFileAttributes attributes(Path file, String failureMessage) {
        try {
            return Files.readAttributes(file, BasicFileAttributes.class);
        } catch (IOException e) {
            throw failure(failureMessage + file, e);
        }
    }

    /**
     * Records a file that is now known to be formatted. A rewritten file is recorded with the attributes it has
     * after the rewrite; a verified one only if it was not touched while it was being processed (the attributes
     * must still be those read before). Files modified within {@link #racyWindowMillis} are not recorded.
     */
    private void recordIfStable(FormatCache cache, String rel, Path file, BasicFileAttributes before,
            boolean rewritten) throws IOException {
        BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class);
        if (!rewritten && (after.size() != before.size()
                || !after.lastModifiedTime().equals(before.lastModifiedTime()))) {
            return;
        }
        if (after.lastModifiedTime().toMillis() > clock.getAsLong() - racyWindowMillis) {
            return;
        }
        cache.record(rel, after);
    }

    /** Version of the in-process import sorter and of the glue around the formatters: bump when their output changes. */
    private static final String TOOLS_VERSION = "impsort-1/glue-1";

    private volatile String eclipseConfigDigest;

    private String javaCacheKey(boolean sortImports) {
        String config = eclipseConfigDigest;
        if (config == null) {
            Path formatConfigFile = projectRoot.resolve(
                    "independent-projects/ide-config/src/main/resources/eclipse-format.xml");
            try {
                config = Files.exists(formatConfigFile) ? sha256(Files.readAllBytes(formatConfigFile)) : "none";
            } catch (IOException e) {
                config = "unreadable:" + System.nanoTime(); // never matches a stored key
            }
            eclipseConfigDigest = config;
        }
        return sha256(("java|" + TOOLS_VERSION + "|sort=" + sortImports + "|config=" + config + "|jdt="
                + classpathIdentity(jdtFormatterClasspath)).getBytes(StandardCharsets.UTF_8));
    }

    private String kotlinCacheKey() {
        return sha256(("kotlin|" + TOOLS_VERSION + "|style=KOTLINLANG_FORMAT|ktfmt="
                + classpathIdentity(ktfmtClasspath)).getBytes(StandardCharsets.UTF_8));
    }

    /** The classpath entries with their size and modification time, so that a jar replaced in place counts too. */
    private static String classpathIdentity(String classpath) {
        if (classpath == null || classpath.isBlank()) return "";
        StringBuilder sb = new StringBuilder();
        for (String entry : classpath.split(File.pathSeparator)) {
            sb.append(entry);
            try {
                BasicFileAttributes a = Files.readAttributes(Path.of(entry), BasicFileAttributes.class);
                sb.append('#').append(a.size()).append('#').append(a.lastModifiedTime().toMillis());
            } catch (IOException | RuntimeException e) {
                sb.append("#missing");
            }
            sb.append(File.pathSeparatorChar);
        }
        return sb.toString();
    }

    private static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ============== Helpers ==============

    /** The loader of a formatter's jars, isolated from the build's own classpath. A seam for tests. */
    URLClassLoader newClassLoader(URL[] urls) {
        return new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
    }

    private static void closeAfterFailure(URLClassLoader cl, Throwable failure) {
        try {
            cl.close();
        } catch (IOException | RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    /**
     * A formatter that cannot run must fail the build: files left unformatted are rejected by the
     * project's own format check, far from the actual cause. Always carry the root cause along.
     */
    private static RuntimeException failure(String message, Exception e) {
        Throwable root = e;
        while (root.getCause() != null) root = root.getCause();
        return new IllegalStateException(message + ": " + root, e);
    }

    private List<Path> collectFiles(Path[] dirs, String extension) {
        List<Path> files = new ArrayList<>();
        for (Path dir : dirs) {
            if (dir == null || !Files.isDirectory(dir)) continue;
            try (var stream = Files.walk(dir)) {
                stream.filter(p -> p.toString().endsWith(extension))
                        .filter(p -> !p.getFileName().toString().equals("module-info.java"))
                        .forEach(files::add);
            } catch (IOException e) {
                // A directory we cannot walk would leave its files silently unformatted.
                throw failure("Cannot list source directory " + dir + " for formatting", e);
            }
        }
        return files;
    }

    public void close() {
        if (jdtFormatter != null && jdtFormatter.classLoader != null) {
            try { jdtFormatter.classLoader.close(); } catch (IOException e) { /* ignore */ }
        }
        if (ktfmtFormatter != null && ktfmtFormatter.classLoader != null) {
            try { ktfmtFormatter.classLoader.close(); } catch (IOException e) { /* ignore */ }
        }
    }
}
