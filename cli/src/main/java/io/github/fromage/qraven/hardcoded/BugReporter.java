package io.github.fromage.qraven.hardcoded;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Interactive {@code --report-bug} mode: collects what a maintainer needs to reproduce a build
 * problem, shows the user exactly what will be in the zip, and only then creates it and opens an
 * issue on the qraven issue tracker.
 * <p>
 * Two modes, depending on whether the project is a git repository with a reachable upstream:
 * <ul>
 * <li><b>git</b>: remote URL and base commit (merge-base with the upstream branch), plus
 * optionally a patch of the user's changes (committed-but-unpushed, uncommitted and untracked);</li>
 * <li><b>fallback</b>: all {@code pom.xml} files and a listing of the project's files.</li>
 * </ul>
 * In both modes the logs, the generated build sources and the environment are included.
 * The project's sources are never included, except as the opt-in patch.
 */
public class BugReporter {

    static final String REPO = "FroMage/qraven";
    static final String ISSUES_URL = "https://github.com/" + REPO + "/issues/new";
    /** GitHub refuses attachments over 25 MB on free accounts. */
    static final long GITHUB_ATTACHMENT_LIMIT = 25L * 1024 * 1024;
    static final long MAX_FILE_SIZE = 10L * 1024 * 1024;
    /** Of a log, only the last bytes are read (the end is where the failure is) and included. */
    static final long MAX_LOG_BYTES = 4L * 1024 * 1024;
    /** Total uncompressed size of the zip, so that it stays under {@link #GITHUB_ATTACHMENT_LIMIT} once compressed or not. */
    static final long MAX_TOTAL_SIZE = 20L * 1024 * 1024;
    static final int MAX_LISTING_ENTRIES = 50_000;
    static final int MAX_URL_BODY_CHARS = 6000;
    private static final int MAX_LOG_TAIL_LINES = 60;
    private static final int MAX_FILES_LISTED_PER_GROUP = 15;

    private static final Set<String> SKIPPED_DIRS = Set.of(".git", "target", "node_modules", ".idea", ".gradle");

    /** File names that must never end up in a report, whatever the mode. */
    private static final List<String> SENSITIVE_GLOBS = List.of(
            ".env*", "*.pem", "*.key", "*.jks", "*.p12", "*.pfx", "*.keystore", "*.p8", "*.ppk", "*.kdbx",
            "*.jceks", "*.truststore", "*.tfvars", "id_rsa*", "id_ed25519*", "id_ecdsa*", "id_dsa*",
            "settings.xml", "settings-security.xml", ".netrc", ".npmrc", ".pypirc", ".pgpass", ".htpasswd",
            ".git-credentials", "gradle.properties", "credentials*", "*.gpg", "*.asc");

    /** Directories whose whole content is sensitive. */
    private static final Set<String> SENSITIVE_DIRS = Set.of(".ssh", ".gnupg", ".aws", ".kube", "secrets", "secret");

    /** The globs, compiled once; matched against the lower-cased file name. */
    private static final List<java.nio.file.PathMatcher> SENSITIVE_MATCHERS = SENSITIVE_GLOBS.stream()
            .map(g -> java.nio.file.FileSystems.getDefault().getPathMatcher("glob:" + g.toLowerCase(Locale.ROOT)))
            .toList();

    /** Where the issue gets created; replaceable so tests (and non-interactive callers) don't touch the network. */
    public interface Submitter {
        /** Submits the issue; returns a description of what was done, for the user. */
        String submit(String title, String body, Path zip) throws IOException, InterruptedException;
    }

    /** One file (or generated text) that will be in the zip. */
    record Entry(String group, String zipPath, Path file, byte[] content, long size) {
    }

    /** What would go in the zip, and what was left out. */
    static final class Contents {
        final List<Entry> entries = new ArrayList<>();
        final List<String> notes = new ArrayList<>();
        /** Human-readable description of how the project state is conveyed. */
        String mode;
        /** Set in git mode only. */
        GitInfo git;

        long totalSize() {
            return entries.stream().mapToLong(Entry::size).sum();
        }

        Map<String, List<Entry>> byGroup() {
            Map<String, List<Entry>> groups = new LinkedHashMap<>();
            for (Entry e : entries) {
                groups.computeIfAbsent(e.group(), k -> new ArrayList<>()).add(e);
            }
            return groups;
        }
    }

    record GitInfo(Path root, String remoteName, String remoteUrl, String upstream, String baseCommit,
            List<String> changedFiles, List<String> untrackedFiles, String patch) {
    }

    private final Path projectDir;
    private final Path outputDir;
    private final BufferedReader in;
    private final PrintStream out;
    private final Submitter submitter;
    private final String qravenVersion;
    private final List<String> commandLineArgs;

    public BugReporter(Path projectDir, Path outputDir, BufferedReader in, PrintStream out,
            Submitter submitter, String qravenVersion, List<String> commandLineArgs) {
        this.projectDir = projectDir;
        this.outputDir = outputDir;
        this.in = in;
        this.out = out;
        this.submitter = submitter;
        this.qravenVersion = qravenVersion;
        this.commandLineArgs = commandLineArgs;
    }

    /** Runs the interactive flow. Returns the process exit code. */
    public int run() throws IOException, InterruptedException {
        out.println("Qraven bug report");
        out.println();
        out.println("This will report a qraven issue (a broken build, a build that differs from Maven, ...)");
        out.println("on https://github.com/" + REPO + "/issues.");
        out.println();
        out.println("PRIVACY: the issue tracker is PUBLIC. A zip of diagnostic files from this project");
        out.println("(" + projectDir + ") will be created, and you will be asked to attach it to the issue.");
        out.println("You will see the exact list of files before anything is created, and you can cancel");
        out.println("at any point. Logs contain absolute paths on this machine (including your user name).");
        out.println();
        if (!confirm("Do you want to report a qraven issue?")) {
            out.println("Cancelled.");
            return 0;
        }

        out.println();
        out.println("Describe the problem: what you ran, what you expected, what happened.");
        out.println("End with an empty line.");
        String description = readDescription();
        if (description.isBlank()) {
            out.println("No description given, cancelled.");
            return 1;
        }

        out.println();
        out.println("Collecting files...");
        Contents contents = collect();

        if (contents.git != null && hasPatch(contents.git)) {
            out.println();
            out.println("Your tree differs from the upstream commit " + shortCommit(contents.git.baseCommit)
                    + " (" + contents.git.remoteUrl + "):");
            listSome(contents.git.changedFiles, "modified/committed");
            listSome(contents.git.untrackedFiles, "untracked");
            out.println("A patch of these changes lets a maintainer reproduce your exact tree. It contains");
            out.println("your actual code changes, and will be public if you attach it to the issue.");
            if (confirm("Include a patch of your changes?")) {
                addPatch(contents);
            } else {
                contents.notes.add("Your changes were NOT included (you declined). Only the upstream commit is recorded.");
            }
        }

        capTotal(contents);
        String envText = environmentText(contents);
        contents.entries.add(textEntry("Environment", "environment.txt", envText));
        contents.entries.add(textEntry("Description", "description.txt", description + "\n"));

        Path zip = outputDir.resolve("qraven-report-"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".zip");
        while (true) {
            printContents(contents, zip);
            String answer = ask("Create this zip? [y]es / [N]o / [l]ist every file: ").toLowerCase();
            if (answer.startsWith("l")) {
                for (Entry e : contents.entries) {
                    out.println("  " + e.zipPath() + "  (" + size(e.size()) + ")");
                }
                out.println();
                continue;
            }
            if (!answer.startsWith("y")) {
                out.println("Cancelled, nothing was created.");
                return 0;
            }
            break;
        }

        writeZip(contents, zip);
        long zipSize = Files.size(zip);
        out.println("Created " + zip + " (" + size(zipSize) + ")");
        if (zipSize > GITHUB_ATTACHMENT_LIMIT) {
            out.println("WARNING: this is over GitHub's 25 MB attachment limit; you will need to trim it or share it another way.");
        }

        String title = title(description);
        String body = issueBody(description, envText, contents);
        out.println();
        out.println("Issue to be created on https://github.com/" + REPO + ":");
        out.println("  Title: " + title);
        out.println("  Body:");
        for (String line : body.split("\n", -1)) {
            out.println("    " + line);
        }
        out.println();
        if (!confirm("Create the issue? (The zip is NOT uploaded automatically.)")) {
            out.println("Not creating the issue. The zip is still at " + zip);
            return 0;
        }
        out.println(submitter.submit(title, body, zip));
        out.println();
        out.println("Please drag and drop this file into the issue (edit the issue on GitHub, or add a comment):");
        out.println("  " + zip);
        return 0;
    }

    // ---------------------------------------------------------------- collection

    Contents collect() throws IOException {
        Contents c = new Contents();
        collectLogs(c);
        collectGeneratedSources(c);
        collectState(c);
        GitInfo git = readGitInfo();
        if (git != null) {
            c.git = git;
            c.mode = "git: upstream " + git.upstream + " (" + git.remoteUrl + ") at " + git.baseCommit;
            c.entries.add(textEntry("Git", "git.txt", gitText(git)));
        } else {
            c.mode = "fallback: not a git repository, or no upstream branch could be found";
            c.notes.add("No git upstream found: including all pom.xml files and a file listing instead.");
            collectPoms(c);
            c.entries.add(textEntry("File listing", "file-listing.txt", fileListing()));
        }
        return c;
    }

    private void collectLogs(Contents c) throws IOException {
        if (!Files.isDirectory(outputDir)) {
            c.notes.add(outputDir + " does not exist: no build has been run here yet.");
            return;
        }
        try (var files = Files.list(outputDir)) {
            for (Path p : (Iterable<Path>) files.filter(f -> f.getFileName().toString().endsWith(".log"))::iterator) {
                addLog(c, "Logs", "logs/" + p.getFileName(), p);
            }
        }
        Path previous = outputDir.resolve("logs");
        if (Files.isDirectory(previous, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try (var files = Files.list(previous)) {
                for (Path p : (Iterable<Path>) files.filter(f -> f.getFileName().toString().endsWith(".log"))::iterator) {
                    addLog(c, "Previous logs", "logs/previous/" + p.getFileName(), p);
                }
            }
        }
    }

    /** What generation learned about each module, which the build reads; the closest thing to the build's input. */
    private void collectState(Contents c) throws IOException {
        Path state = outputDir.resolve("state.cbor");
        if (Files.isRegularFile(state, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            addFile(c, "Generation state (qraven --dump-module <artifactId> prints a module of it)",
                    "generated/state.cbor", state);
        }
    }

    private void collectGeneratedSources(Contents c) throws IOException {
        for (String name : List.of("build-src", "bootstrap-src")) {
            Path dir = outputDir.resolve(name);
            if (Files.isDirectory(dir)) {
                walk(dir, p -> {
                    String rel = dir.relativize(p).toString().replace('\\', '/');
                    addFile(c, "Generated build sources", "generated/" + name + "/" + rel, p);
                    return true;
                }, false);
            }
        }
    }

    private void collectPoms(Contents c) throws IOException {
        walk(projectDir, p -> {
            if (p.getFileName().toString().equals("pom.xml")) {
                String rel = projectDir.relativize(p).toString().replace('\\', '/');
                addFile(c, "Poms", "poms/" + rel, p);
            }
            return true;
        }, true);
    }

    private String fileListing() throws IOException {
        StringBuilder sb = new StringBuilder();
        int[] count = { 0 };
        walk(projectDir, p -> {
            if (count[0]++ >= MAX_LISTING_ENTRIES) {
                return false;
            }
            if (!isSensitive(projectDir.relativize(p))) {
                sb.append(projectDir.relativize(p).toString().replace('\\', '/')).append('\n');
            }
            return true;
        }, true);
        if (count[0] > MAX_LISTING_ENTRIES) {
            sb.append("... truncated after ").append(MAX_LISTING_ENTRIES).append(" files\n");
        }
        return sb.toString();
    }

    private interface FileVisitor {
        /** Returns false to stop the walk. */
        boolean file(Path p) throws IOException;
    }

    private void walk(Path root, FileVisitor visitor, boolean skipBuildDirs) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (skipBuildDirs && !dir.equals(root) && SKIPPED_DIRS.contains(dir.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isRegularFile() && !visitor.file(file)) {
                    return FileVisitResult.TERMINATE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                // an unreadable entry must not abort the whole report
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void addFile(Contents c, String group, String zipPath, Path file) throws IOException {
        if (Files.isSymbolicLink(file)) {
            // a link could point anywhere (e.g. ~/.ssh/id_rsa), and only its own name is checked below
            c.notes.add("Excluded (symbolic link): " + file.getFileName());
            return;
        }
        if (isSensitive(file)) {
            c.notes.add("Excluded (looks sensitive): " + file.getFileName());
            return;
        }
        long size = Files.size(file);
        if (size > MAX_FILE_SIZE) {
            c.notes.add("Excluded (over " + size(MAX_FILE_SIZE) + "): " + file.getFileName() + " (" + size(size) + ")");
            return;
        }
        c.entries.add(new Entry(group, zipPath, file, null, size));
    }

    static boolean isSensitive(Path file) {
        for (Path part : file) {
            if (SENSITIVE_DIRS.contains(part.toString().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        if (file.getFileName() == null) {
            return false;
        }
        Path name = Path.of(file.getFileName().toString().toLowerCase(Locale.ROOT));
        for (java.nio.file.PathMatcher m : SENSITIVE_MATCHERS) {
            if (m.matches(name)) {
                return true;
            }
        }
        return false;
    }

    private static final String REDACTED = "[REDACTED]";

    /** Best-effort patterns for secrets in log text, most specific first. Not a guarantee of completeness. */
    private static final List<Pattern> REDACT_WHOLE = List.of(
            Pattern.compile("\\b(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})"),
            Pattern.compile("\\b(?:glpat-|xox[abprs]-|AKIA|AIza)[A-Za-z0-9_\\-]{12,}"),
            Pattern.compile("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=\\-]{8,}"));
    /** Keeps the group(1) prefix, replaces the rest. */
    private static final List<Pattern> REDACT_VALUE = List.of(
            // Authorization: Basic xxx / Authorization: token xxx / Authorization=...
            Pattern.compile("(?i)(\\bauthorization\"?\\s*[:=]\\s*\"?(?:(?:basic|bearer|token|digest)\\s+)?)[^\\s\"',;]+"),
            // https://user:pass@host and https://token@host
            Pattern.compile("(?i)([a-z][a-z0-9+.-]*://)[^/\\s@]+@"),
            // <password>x</password>
            Pattern.compile("(?i)(<(password|passphrase|secret|token|privateKey|apiKey)>)[^<]*(?=</\\2>)"),
            // -Dfoo.password=x, FOO_TOKEN=x, "secret": "x", password: x
            Pattern.compile("(?i)([\\w.\\-]*(?:password|passwd|passphrase|token|secret|api[_.-]?key|credentials?)[\\w.\\-]*\"?\\s*[=:]\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s\"',;]+)"));

    /** Masks credentials in text that is about to be published. Best effort: tokens, auth headers, URL userinfo, secret-like properties. */
    static String redact(String text) {
        String t = text;
        for (Pattern p : REDACT_WHOLE) {
            t = p.matcher(t).replaceAll(REDACTED);
        }
        t = REDACT_VALUE.get(0).matcher(t).replaceAll("$1" + REDACTED);
        t = REDACT_VALUE.get(1).matcher(t).replaceAll("$1" + REDACTED + "@");
        t = REDACT_VALUE.get(2).matcher(t).replaceAll("$1" + REDACTED);
        t = REDACT_VALUE.get(3).matcher(t).replaceAll("$1" + REDACTED);
        return t;
    }

    /** The last {@link #MAX_LOG_BYTES} of a log (whole lines), redacted; reads no more than that. */
    private void addLog(Contents c, String group, String zipPath, Path file) throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            c.notes.add("Excluded (symbolic link or not a regular file): " + file.getFileName());
            return;
        }
        if (isSensitive(file)) {
            c.notes.add("Excluded (looks sensitive): " + file.getFileName());
            return;
        }
        String text = readTail(file, MAX_LOG_BYTES);
        boolean truncated = text.startsWith(TRUNCATED_MARK);
        if (truncated) {
            c.notes.add(file.getFileName() + ": only the last " + size(MAX_LOG_BYTES) + " are included");
        }
        c.entries.add(textEntry(group, zipPath, redact(text)));
    }

    private static final String TRUNCATED_MARK = "[... earlier output cut by qraven --report-bug ...]\n";

    /** The last {@code max} bytes of a file, starting at a line start; prefixed with a mark if cut. */
    static String readTail(Path file, long max) throws IOException {
        try (java.nio.channels.SeekableByteChannel ch = Files.newByteChannel(file)) {
            long len = ch.size();
            long start = Math.max(0, len - max);
            ch.position(start);
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate((int) (len - start));
            while (buf.hasRemaining() && ch.read(buf) > 0) {
                // fill
            }
            byte[] bytes = buf.array();
            int off = 0;
            if (start > 0) {
                while (off < buf.position() && bytes[off] != '\n') {
                    off++;
                }
                off = Math.min(off + 1, buf.position());
            }
            String text = new String(bytes, off, buf.position() - off, StandardCharsets.UTF_8);
            return start > 0 ? TRUNCATED_MARK + text : text;
        }
    }

    /** Drops the entries that would take the zip over {@link #MAX_TOTAL_SIZE}; the small last ones are kept by the caller ordering. */
    private static void capTotal(Contents c) {
        long total = 0;
        List<Entry> kept = new ArrayList<>();
        for (Entry e : c.entries) {
            boolean essential = e.group().equals("Environment") || e.group().equals("Description");
            if (!essential && total + e.size() > MAX_TOTAL_SIZE) {
                c.notes.add("Excluded (the zip would exceed " + size(MAX_TOTAL_SIZE) + "): " + e.zipPath()
                        + " (" + size(e.size()) + ")");
                continue;
            }
            total += e.size();
            kept.add(e);
        }
        c.entries.clear();
        c.entries.addAll(kept);
    }

    private static Entry textEntry(String group, String zipPath, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return new Entry(group, zipPath, null, bytes, bytes.length);
    }

    // ---------------------------------------------------------------- git

    GitInfo readGitInfo() {
        Optional<String> top = git(projectDir, "rev-parse", "--show-toplevel");
        if (top.isEmpty()) {
            return null;
        }
        Path root = Path.of(top.get());
        String upstream = git(root, "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{upstream}")
                .orElse(null);
        if (upstream == null) {
            // no tracking branch: fall back to the default branch of origin
            upstream = git(root, "symbolic-ref", "--short", "refs/remotes/origin/HEAD").orElse(null);
        }
        if (upstream == null || !upstream.contains("/")) {
            return null;
        }
        String remoteName = upstream.substring(0, upstream.indexOf('/'));
        Optional<String> url = git(root, "remote", "get-url", remoteName).map(BugReporter::stripCredentials);
        Optional<String> base = git(root, "merge-base", "HEAD", upstream);
        if (url.isEmpty() || base.isEmpty()) {
            return null;
        }
        // NUL-separated: otherwise git quotes non-ASCII names ("\303\251.txt") and they can't be opened
        List<String> changed = nulSeparated(git(root, "diff", "--name-only", "-z", base.get(), "--", ".")
                .orElse(""));
        List<String> untracked = nulSeparated(git(root, "ls-files", "-z", "--others", "--exclude-standard")
                .orElse(""));
        changed.removeIf(f -> isSensitive(Path.of(f)));
        untracked.removeIf(f -> isSensitive(Path.of(f)));
        return new GitInfo(root, remoteName, url.get(), upstream, base.get(), changed, untracked, null);
    }

    private static final Pattern URL_USERINFO = Pattern.compile("^([A-Za-z][A-Za-z0-9+.-]*://)[^/?#]*@");

    /** Drops the {@code user:token@} part of a remote URL, which must never reach a public issue. */
    static String stripCredentials(String url) {
        return URL_USERINFO.matcher(url.strip()).replaceFirst("$1");
    }

    private static boolean hasPatch(GitInfo g) {
        return !g.changedFiles().isEmpty() || !g.untrackedFiles().isEmpty();
    }

    private void addPatch(Contents c) throws IOException {
        GitInfo g = c.git;
        List<String> args = new ArrayList<>(List.of("diff", "--no-color", g.baseCommit(), "--", "."));
        for (String glob : SENSITIVE_GLOBS) {
            args.add(":(exclude,icase,glob)**/" + glob);
        }
        for (String dir : SENSITIVE_DIRS) {
            args.add(":(exclude,icase,glob)**/" + dir + "/**");
        }
        String patch = git(g.root(), args.toArray(String[]::new)).orElse("");
        if (!patch.isEmpty()) {
            Entry e = textEntry("Your changes (patch)", "changes/changes.patch", patch + "\n");
            if (e.size() > MAX_FILE_SIZE) {
                c.notes.add("Patch excluded (over " + size(MAX_FILE_SIZE) + "): " + size(e.size()));
            } else {
                c.entries.add(e);
            }
        }
        for (String f : g.untrackedFiles()) {
            try {
                addFile(c, "Your changes (untracked files)", "changes/untracked/" + f, g.root().resolve(f));
            } catch (IOException | java.nio.file.InvalidPathException e) {
                c.notes.add("Excluded (unreadable): " + f);
            }
        }
    }

    private static String gitText(GitInfo g) {
        return "remote: " + g.remoteName() + " " + g.remoteUrl() + "\n"
                + "upstream: " + g.upstream() + "\n"
                + "base commit (merge-base of HEAD and upstream): " + g.baseCommit() + "\n"
                + "modified/committed files: " + g.changedFiles().size() + "\n"
                + "untracked files: " + g.untrackedFiles().size() + "\n";
    }

    private static Optional<String> git(Path dir, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        return exec(dir, cmd).filter(s -> !s.isEmpty());
    }

    /** Exit code and (capped) standard output of a finished command. */
    record ExecResult(int exitCode, String output) {
    }

    static Optional<String> exec(Path dir, List<String> cmd) {
        return run(dir, cmd).filter(r -> r.exitCode() == 0).map(r -> r.output().stripTrailing());
    }

    /** Runs a command with a 30 second timeout; empty if it could not be run or timed out. */
    static Optional<ExecResult> run(Path dir, List<String> cmd) {
        try {
            Process p = new ProcessBuilder(cmd).directory(dir.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            p.getOutputStream().close();
            // read on another thread so that the timeout applies to a command that hangs
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream is = p.getInputStream()) {
                    byte[] chunk = new byte[8192];
                    int n;
                    while ((n = is.read(chunk)) >= 0) {
                        synchronized (buf) {
                            // keep one byte more than the limit, so that callers see it was exceeded
                            buf.write(chunk, 0, (int) Math.min(n, MAX_FILE_SIZE + 1 - buf.size()));
                        }
                    }
                } catch (IOException e) {
                    // the process was killed, or died
                }
            }, "qraven-report-exec");
            reader.setDaemon(true);
            reader.start();
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return Optional.empty();
            }
            reader.join(5000);
            synchronized (buf) {
                return Optional.of(new ExecResult(p.exitValue(), buf.toString(StandardCharsets.UTF_8)));
            }
        } catch (IOException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private static List<String> nulSeparated(String s) {
        List<String> l = new ArrayList<>();
        for (String name : s.split("\0")) {
            if (!name.isBlank()) {
                l.add(name);
            }
        }
        return l;
    }

    // ---------------------------------------------------------------- output

    private String environmentText(Contents c) {
        StringBuilder sb = new StringBuilder();
        sb.append("qraven: ").append(qravenVersion).append('\n');
        sb.append("java: ").append(System.getProperty("java.version")).append(" (")
                .append(System.getProperty("java.vendor")).append(")\n");
        sb.append("os: ").append(System.getProperty("os.name")).append(' ')
                .append(System.getProperty("os.version")).append(' ')
                .append(System.getProperty("os.arch")).append('\n');
        sb.append("command line: qraven ").append(String.join(" ", commandLineArgs)).append('\n');
        sb.append("project state: ").append(c.mode).append('\n');
        return sb.toString();
    }

    private void printContents(Contents c, Path zip) {
        out.println();
        out.println("The zip " + zip.getFileName() + " will contain:");
        for (Map.Entry<String, List<Entry>> group : c.byGroup().entrySet()) {
            List<Entry> es = group.getValue();
            long total = es.stream().mapToLong(Entry::size).sum();
            out.println("  " + group.getKey() + ": " + es.size() + " file" + (es.size() == 1 ? "" : "s")
                    + ", " + size(total));
            if (es.size() <= MAX_FILES_LISTED_PER_GROUP) {
                for (Entry e : es) {
                    out.println("      " + e.zipPath());
                }
            }
        }
        out.println("  Total: " + size(c.totalSize()) + " uncompressed (the zip will be smaller)");
        for (String note : c.notes) {
            out.println("  Note: " + note);
        }
        out.println();
        out.println("Your project's source code is NOT included" + (c.git != null
                ? " (other than the patch, if you chose to include it)." : "."));
    }

    private void listSome(List<String> files, String what) {
        if (files.isEmpty()) {
            return;
        }
        out.println("  " + files.size() + " " + what + " file" + (files.size() == 1 ? "" : "s") + ":");
        files.stream().limit(MAX_FILES_LISTED_PER_GROUP).forEach(f -> out.println("      " + f));
        if (files.size() > MAX_FILES_LISTED_PER_GROUP) {
            out.println("      ... and " + (files.size() - MAX_FILES_LISTED_PER_GROUP) + " more");
        }
    }

    private void writeZip(Contents c, Path zip) throws IOException {
        Files.createDirectories(zip.getParent());
        try (OutputStream os = Files.newOutputStream(zip); ZipOutputStream z = new ZipOutputStream(os)) {
            for (Entry e : c.entries) {
                z.putNextEntry(new ZipEntry(e.zipPath()));
                if (e.content() != null) {
                    z.write(e.content());
                } else {
                    try (InputStream is = Files.newInputStream(e.file())) {
                        is.transferTo(z);
                    }
                }
                z.closeEntry();
            }
        }
    }

    static String title(String description) {
        String first = description.strip().split("\n", 2)[0].strip();
        if (first.length() > 80) {
            first = first.substring(0, 77) + "...";
        }
        return "Build problem: " + first;
    }

    String issueBody(String description, String envText, Contents c) {
        StringBuilder sb = new StringBuilder();
        sb.append(description.strip()).append("\n\n");
        sb.append("### Environment\n```\n").append(envText).append("```\n\n");
        if (c.git != null) {
            sb.append("### Git state\n```\n").append(gitText(c.git)).append("```\n\n");
        }
        String tail = failureTail();
        if (tail != null) {
            sb.append("### End of build.log\n```\n").append(tail).append("\n```\n\n");
        }
        sb.append("_Reported with `qraven --report-bug`. A zip of diagnostics is attached below._\n");
        return sb.toString();
    }

    /** The build failure summary if there is one, otherwise the last lines of build.log. */
    private String failureTail() {
        Path log = outputDir.resolve("build.log");
        if (!Files.isRegularFile(log, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            // bounded: a build.log can be gigabytes
            List<String> all = redact(readTail(log, MAX_LOG_BYTES)).lines().toList();
            int summary = all.lastIndexOf("=== BUILD FAILURE SUMMARY ===");
            int from = summary >= 0 ? summary : Math.max(0, all.size() - MAX_LOG_TAIL_LINES);
            List<String> tail = all.subList(from, all.size());
            if (tail.size() > MAX_LOG_TAIL_LINES) {
                tail = tail.subList(0, MAX_LOG_TAIL_LINES);
            }
            return String.join("\n", tail);
        } catch (IOException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- interaction

    private String readDescription() throws IOException {
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = in.readLine()) != null && !line.isEmpty()) {
            sb.append(line).append('\n');
        }
        return sb.toString().strip();
    }

    private String ask(String prompt) throws IOException {
        out.print(prompt);
        out.flush();
        String line = in.readLine();
        return line == null ? "" : line.strip();
    }

    private boolean confirm(String question) throws IOException {
        return ask(question + " [y/N] ").toLowerCase().startsWith("y");
    }

    static String size(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        }
        return String.format("%.1f MB", bytes / (1024.0 * 1024));
    }

    private static String shortCommit(String commit) {
        return commit.length() > 10 ? commit.substring(0, 10) : commit;
    }

    // ---------------------------------------------------------------- submitting the issue

    /** Uses {@code gh} if it is installed and logged in, otherwise opens a pre-filled issue form in the browser. */
    public static Submitter defaultSubmitter(PrintStream out) {
        return (title, body, zip) -> {
            // the exit code tells whether gh is logged in; some versions print the status on stderr only
            if (run(Path.of("."), List.of("gh", "auth", "status")).filter(r -> r.exitCode() == 0).isPresent()) {
                Path bodyFile = Files.createTempFile("qraven-issue", ".md");
                try {
                    Files.writeString(bodyFile, body, StandardCharsets.UTF_8);
                    Optional<ExecResult> created = run(Path.of("."), List.of("gh", "issue", "create", "-R", REPO,
                            "--title", title, "--body-file", bodyFile.toString()));
                    if (created.isPresent() && created.get().exitCode() == 0) {
                        // success without a URL must not fall through to the browser: that would create a duplicate
                        String url = created.get().output().strip();
                        return url.isEmpty() ? "Created the issue (gh printed no URL)." : "Created issue: " + url;
                    }
                    out.println("gh failed to create the issue, opening the browser instead.");
                } finally {
                    Files.deleteIfExists(bodyFile);
                }
            }
            String url = prefilledUrl(title, body);
            boolean opened = openBrowser(url);
            return (opened ? "Opened your browser on the issue form (review it and click \"Submit new issue\"):\n"
                    : "Could not open a browser. Open this URL to create the issue:\n") + url;
        };
    }

    public static String prefilledUrl(String title, String body) {
        String marker = "\n\n_(truncated, see the attached zip)_";
        String b = body;
        if (encode(b).length() > MAX_URL_BODY_CHARS) {
            while (encode(closeFence(b) + marker).length() > MAX_URL_BODY_CHARS && b.length() > 100) {
                b = b.substring(0, (int) (b.length() * 0.9));
            }
            b = closeFence(b) + marker;
        }
        return ISSUES_URL + "?title=" + encode(title) + "&body=" + encode(b);
    }

    /** Cleans up a body cut at an arbitrary char: no lone high surrogate, no unclosed code fence. */
    private static String closeFence(String b) {
        if (!b.isEmpty() && Character.isHighSurrogate(b.charAt(b.length() - 1))) {
            b = b.substring(0, b.length() - 1);
        }
        int fences = 0;
        for (int i = b.indexOf("```"); i >= 0; i = b.indexOf("```", i + 3)) {
            fences++;
        }
        return fences % 2 == 0 ? b : b + "\n```";
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static boolean openBrowser(String url) {
        String os = System.getProperty("os.name", "").toLowerCase();
        List<String> cmd = os.contains("mac") ? List.of("open", url)
                : os.contains("win") ? List.of("cmd", "/c", "start", "", url.replace("&", "^&"))
                        : List.of("xdg-open", url);
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            // some launchers stay alive as long as the browser does: only a quick failure is an error
            return !p.waitFor(3, TimeUnit.SECONDS) || p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
