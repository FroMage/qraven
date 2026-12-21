package io.github.fromage.qraven.hardcoded.runtime;

import io.github.fromage.qraven.hardcoded.AtomicFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Remembers which source files were verified (or rewritten) as formatted, so that the formatter and the import
 * sorter skip them on the next build. One instance per module and source tree, used by one thread, and backed by
 * its own file: nothing is shared between the modules that are built in parallel.
 * <p>
 * An entry says "this file, with this size and this modification time, was formatted under this configuration".
 * The whole file is bound to a configuration key (formatter config, tool versions): another key means an empty
 * cache. A missing, unreadable, corrupt or old-schema file is an empty cache, never an error, and a cache that
 * cannot be written is only a missed optimisation.
 * <p>
 * File format (UTF-8 text): the magic line, the configuration key, then one {@code size TAB mtimeNanos TAB path}
 * line per file, the path relative to the source directory.
 */
final class FormatCache {

    static final String MAGIC = "qraven-format-cache/1";

    private final Path file;
    private final String configKey;
    private final Map<String, String> previous;
    private final Map<String, String> current = new HashMap<>();

    private FormatCache(Path file, String configKey, Map<String, String> previous) {
        this.file = file;
        this.configKey = configKey;
        this.previous = previous;
    }

    /** Never throws: whatever is wrong with the file, the result is an empty cache. */
    static FormatCache load(Path file, String configKey) {
        Map<String, String> entries = new HashMap<>();
        try {
            if (file != null && Files.isRegularFile(file)) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                if (lines.size() >= 2 && lines.get(0).equals(MAGIC) && lines.get(1).equals(configKey)) {
                    for (int i = 2; i < lines.size(); i++) {
                        String[] parts = lines.get(i).split("\t", 3);
                        if (parts.length != 3) {
                            entries.clear(); // corrupt: trust nothing in it
                            break;
                        }
                        Long.parseLong(parts[0]);
                        Long.parseLong(parts[1]);
                        entries.put(parts[2], parts[0] + "\t" + parts[1]);
                    }
                }
            }
        } catch (Exception e) {
            entries.clear();
        }
        return new FormatCache(file, configKey, entries);
    }

    private static String stamp(BasicFileAttributes attrs) {
        return attrs.size() + "\t" + attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS);
    }

    /** Whether the file, as it is now, is the one that was recorded as formatted. */
    boolean isFormatted(String relativePath, BasicFileAttributes now) {
        return stamp(now).equals(previous.get(relativePath));
    }

    /** Keeps the entry of a file that was skipped. */
    void keep(String relativePath, BasicFileAttributes now) {
        current.put(relativePath, stamp(now));
    }

    /**
     * Records a file that has just been verified or rewritten as formatted; {@code now} are its attributes after
     * that. A name that cannot be written on one line is not recorded.
     */
    void record(String relativePath, BasicFileAttributes now) {
        if (relativePath.indexOf('\n') >= 0 || relativePath.indexOf('\r') >= 0) {
            return;
        }
        current.put(relativePath, stamp(now));
    }

    /** Writes the cache atomically, unless nothing changed. Failures are reported and ignored. */
    void save() {
        if (file == null || current.equals(previous) && Files.isRegularFile(file)) {
            return;
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path temp = AtomicFiles.tempFor(file);
            try {
                StringBuilder sb = new StringBuilder();
                sb.append(MAGIC).append('\n').append(configKey).append('\n');
                for (Map.Entry<String, String> e : current.entrySet()) {
                    sb.append(e.getValue()).append('\t').append(e.getKey()).append('\n');
                }
                Files.writeString(temp, sb, StandardCharsets.UTF_8);
                AtomicFiles.moveInto(temp, file);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("WARNING: could not write the format cache " + file + ": " + e);
        }
    }
}
