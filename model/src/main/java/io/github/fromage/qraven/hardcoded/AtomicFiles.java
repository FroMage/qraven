package io.github.fromage.qraven.hardcoded;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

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
}
