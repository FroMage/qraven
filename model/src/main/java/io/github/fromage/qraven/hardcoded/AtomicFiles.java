package io.github.fromage.qraven.hardcoded;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Collection;
import java.util.regex.Pattern;

/**
 * Writes files that later steps trust by their presence and modification time, so that an interruption can never
 * leave a truncated file under the final name: the content goes to a temporary file in the same directory and is
 * then moved into place, atomically where the file system supports it.
 */
public final class AtomicFiles {

    private AtomicFiles() {
    }

    /** Copies {@code source} to {@code target}, replacing it; {@code target} is never seen half-written. */
    public static void copy(Path source, Path target) throws IOException {
        Path temp = tempFor(target);
        try {
            Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING);
            moveInto(temp, target);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** Creates a temporary file next to {@code target}, to be written and then passed to {@link #moveInto}. */
    public static Path tempFor(Path target) throws IOException {
        return Files.createTempFile(target.toAbsolutePath().getParent(), target.getFileName().toString(), ".tmp");
    }

    /** Moves {@code temp} (in the same directory) over {@code target}, atomically if possible. */
    public static void moveInto(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Deletes the temporary files an interrupted write (a kill -9 skips the {@code finally} that removes them) left
     * in {@code dir}, and returns how many it removed. Only a file named exactly like {@link #tempFor} would have
     * named it for one of {@code targetNames} (the target name, a decimal number, {@code .tmp}) is considered, and
     * only if it was last modified at least {@code minAge} ago, so a write in progress by a concurrent qraven is
     * left alone. The directory is listed once, without descending into it; the only other cost is one stat per
     * matching name, and a missing {@code dir} is not an error.
     */
    public static int sweepStale(Path dir, Collection<String> targetNames, Duration minAge) {
        StringBuilder names = new StringBuilder();
        for (String name : targetNames) {
            names.append(names.isEmpty() ? "" : "|").append(Pattern.quote(name));
        }
        Pattern stale = Pattern.compile("(?:" + names + ")[0-9]+\\.tmp");
        long cutoff = System.currentTimeMillis() - minAge.toMillis();
        int removed = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir,
                entry -> stale.matcher(entry.getFileName().toString()).matches())) {
            for (Path entry : entries) {
                try {
                    if (Files.isRegularFile(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                            && Files.getLastModifiedTime(entry).toMillis() <= cutoff
                            && Files.deleteIfExists(entry)) {
                        removed++;
                    }
                } catch (IOException e) {
                    // best effort: a file that can't be removed now is tried again by the next run
                }
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException e) {
            // no output directory yet, or unreadable: nothing to sweep
        }
        return removed;
    }
}
