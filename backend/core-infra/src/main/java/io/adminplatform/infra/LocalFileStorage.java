package io.adminplatform.infra;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.file.AsyncFile;
import io.vertx.core.file.OpenOptions;
import java.nio.file.Path;
import java.util.Objects;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Vert.x async local filesystem implementation of {@link FileStorage} with path-traversal protection.
 */
public final class LocalFileStorage implements FileStorage {
    private static final Logger LOG = LoggerFactory.getLogger(LocalFileStorage.class);
    private static final Pattern SAFE_FILENAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");

    private final Vertx vertx;
    private final Path baseDir;

    public LocalFileStorage(Vertx vertx, Path baseDir) {
        this.vertx = Objects.requireNonNull(vertx, "vertx");
        this.baseDir = Objects.requireNonNull(baseDir, "baseDir").toAbsolutePath().normalize();
    }

    public Path baseDir() {
        return baseDir;
    }

    /**
     * Validates that {@code relativeName} is a single safe filename inside {@code baseDir}.
     */
    public static Path resolveSafePath(Path baseDir, String relativeName) {
        Objects.requireNonNull(baseDir, "baseDir");
        if (relativeName == null || relativeName.isBlank() || !SAFE_FILENAME.matcher(relativeName).matches()) {
            throw new IllegalArgumentException("Invalid storage filename");
        }
        Path normalizedBase = baseDir.toAbsolutePath().normalize();
        Path resolved = normalizedBase.resolve(relativeName).normalize();
        if (!resolved.startsWith(normalizedBase) || resolved.equals(normalizedBase)) {
            throw new IllegalArgumentException("Storage path escapes base directory");
        }
        return resolved;
    }

    public Path resolve(String relativePath) {
        return resolveSafePath(baseDir, relativePath);
    }

    public Future<Void> ensureDirectory() {
        return vertx.fileSystem().mkdirs(baseDir.toString());
    }

    public Future<AsyncFile> openWrite(String relativePath) {
        Path target = resolve(relativePath);
        return ensureDirectory().compose(ignored -> vertx.fileSystem().open(
                target.toString(),
                new OpenOptions().setWrite(true).setCreate(true).setTruncateExisting(true)));
    }

    @Override
    public Future<Void> write(String relativePath, Buffer content) {
        Objects.requireNonNull(content, "content");
        Path target = resolve(relativePath);
        return ensureDirectory().compose(ignored -> vertx.fileSystem().writeFile(target.toString(), content));
    }

    @Override
    public Future<Buffer> read(String relativePath) {
        Path target = resolve(relativePath);
        return vertx.fileSystem().readFile(target.toString());
    }

    @Override
    public Future<Boolean> exists(String relativePath) {
        Path target = resolve(relativePath);
        return vertx.fileSystem().exists(target.toString());
    }

    @Override
    public Future<Void> delete(String relativePath) {
        Path target = resolve(relativePath);
        return vertx.fileSystem().delete(target.toString());
    }

    /**
     * Deletes {@code relativePath} if valid and present, ignoring invalid names or missing files.
     */
    public Future<Void> deleteQuietly(String relativePath) {
        Path target;
        try {
            target = resolve(relativePath);
        } catch (IllegalArgumentException bad) {
            return Future.succeededFuture();
        }
        return vertx.fileSystem().delete(target.toString()).recover(err -> {
            LOG.debug("Ignoring missing file during deleteQuietly: {}", target, err);
            return Future.succeededFuture();
        });
    }
}
