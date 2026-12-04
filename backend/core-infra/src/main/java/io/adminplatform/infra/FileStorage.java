package io.adminplatform.infra;

import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;

/**
 * Abstraction for reading, writing, and deleting binary objects by safe relative path.
 */
public interface FileStorage {
    Future<Void> write(String relativePath, Buffer content);

    Future<Buffer> read(String relativePath);

    Future<Boolean> exists(String relativePath);

    Future<Void> delete(String relativePath);
}
