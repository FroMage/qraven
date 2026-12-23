package io.github.fromage.qraven.hardcoded;

import org.apache.maven.model.building.FileModelSource;
import org.apache.maven.model.building.ModelSource2;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.function.BiConsumer;

/**
 * A pom file the model builder reads: the file is read once, and the very bytes the builder parses are handed to
 * {@code onRead} (with the pom's normalized absolute path), so that they can be hashed without reading the file
 * again, where an edit made in between would be hashed but not parsed.
 * <p>
 * It is a {@link FileModelSource} (same equality, same error messages: the bytes are read with a
 * {@link FileInputStream} as it does), and the poms found through {@code relativePath} are such sources too.
 */
final class HashingModelSource extends FileModelSource {

    private final BiConsumer<Path, byte[]> onRead;

    HashingModelSource(File pom, BiConsumer<Path, byte[]> onRead) {
        super(pom);
        this.onRead = onRead;
    }

    @Override
    public InputStream getInputStream() throws IOException {
        byte[] bytes;
        try (InputStream in = new FileInputStream(getFile())) {
            bytes = in.readAllBytes();
        }
        onRead.accept(getFile().toPath().toAbsolutePath().normalize(), bytes);
        return new ByteArrayInputStream(bytes);
    }

    @Override
    public ModelSource2 getRelatedSource(String relPath) {
        ModelSource2 related = super.getRelatedSource(relPath);
        if (related instanceof FileModelSource file) {
            return new HashingModelSource(file.getPomFile(), onRead);
        }
        return related;
    }
}
