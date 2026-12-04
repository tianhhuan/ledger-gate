package io.adminplatform.infra;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class LocalFileStorageTest {
    @Test
    void rejectsPathTraversalAndUnsafeNames(@TempDir Path dir) {
        assertEquals(dir.toAbsolutePath().normalize().resolve("sample_1.png"),
                LocalFileStorage.resolveSafePath(dir, "sample_1.png"));
        assertThrows(IllegalArgumentException.class, () -> LocalFileStorage.resolveSafePath(dir, "../escape.txt"));
        assertThrows(IllegalArgumentException.class, () -> LocalFileStorage.resolveSafePath(dir, "sub/file.txt"));
        assertThrows(IllegalArgumentException.class, () -> LocalFileStorage.resolveSafePath(dir, "..\\win.txt"));
        assertThrows(IllegalArgumentException.class, () -> LocalFileStorage.resolveSafePath(dir, ".hidden"));
        assertThrows(IllegalArgumentException.class, () -> LocalFileStorage.resolveSafePath(dir, ""));
        assertThrows(IllegalArgumentException.class, () -> LocalFileStorage.resolveSafePath(dir, null));
    }

    @Test
    void writesReadsExistsAndDeletesAsync(@TempDir Path dir) throws Exception {
        Vertx vertx = Vertx.vertx();
        try {
            FileStorage storage = new LocalFileStorage(vertx, dir.resolve("nested"));
            assertFalse(await(storage.exists("item.bin")));

            Buffer payload = Buffer.buffer("binary-content");
            await(storage.write("item.bin", payload));
            assertTrue(await(storage.exists("item.bin")));
            assertEquals(payload, await(storage.read("item.bin")));

            await(storage.delete("item.bin"));
            assertFalse(await(storage.exists("item.bin")));

            await(((LocalFileStorage) storage).deleteQuietly("missing.bin"));
            await(((LocalFileStorage) storage).deleteQuietly("../bad.bin"));
        } finally {
            await(vertx.close());
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }
}
