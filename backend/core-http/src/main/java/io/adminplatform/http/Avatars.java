package io.adminplatform.http;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.persistence.UserRepository;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.file.CopyOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import java.nio.file.Path;
import java.util.UUID;

final class Avatars {
    static final long FILE_LIMIT = 5L * 1024 * 1024;
    private static final String PREFIX = "/avatars/";
    private static final String NAME = "[0-9a-f-]{36}\\.(png|jpg|webp)";
    private final Path directory;
    private final UserRepository users;

    Avatars(Path directory, UserRepository users) {
        this.directory = directory.toAbsolutePath().normalize();
        this.users = users;
    }

    String uploadDirectory() { return directory.resolve(".uploads").toString(); }

    Future<JsonObject> upload(RoutingContext ctx, Actor actor) {
        var uploads = ctx.fileUploads();
        if (uploads.size() != 1 || !uploads.getFirst().name().equals("file") || !ctx.request().formAttributes().isEmpty())
            return Future.failedFuture(ApiException.invalid("file", "Exactly one file is required"));
        var upload = uploads.getFirst();
        if (upload.size() > FILE_LIMIT) return Future.failedFuture(new ApiException(413, "PAYLOAD_TOO_LARGE", "Avatar exceeds 5 MiB"));
        if (upload.size() == 0) return Future.failedFuture(ApiException.invalid("file", "Image is empty"));
        var fs = ctx.vertx().fileSystem();
        return fs.readFile(upload.uploadedFileName()).compose(bytes -> {
            String extension = extension(bytes);
            if (extension == null || !contentType(extension).equalsIgnoreCase(upload.contentType()))
                return Future.failedFuture(new ApiException(415, "UNSUPPORTED_MEDIA_TYPE", "Expected a JPEG, PNG or WebP image"));
            String filename = UUID.randomUUID() + "." + extension;
            String target = directory.resolve(filename).toString();
            return fs.move(upload.uploadedFileName(), target, new CopyOptions()).compose(ignored ->
                    users.setAvatar(actor, PREFIX + filename).compose(change -> {
                        String previous = change.previousUrl();
                        if (previous != null && previous.startsWith(PREFIX) && previous.substring(PREFIX.length()).matches(NAME)) {
                            fs.delete(directory.resolve(previous.substring(PREFIX.length())).toString()).onFailure(failure ->
                                    org.slf4j.LoggerFactory.getLogger(Avatars.class).warn("Could not remove previous avatar", failure));
                        }
                        return Future.succeededFuture(new JsonObject().put("avatarUrl", change.profile().getValue("avatarUrl"))
                                .put("updatedAt", change.profile().getValue("updatedAt")));
                    }, failure -> fs.delete(target).transform(deleted -> Future.failedFuture(failure))));
        });
    }

    void read(RoutingContext ctx) {
        String filename = ctx.pathParam("name");
        if (!filename.matches(NAME)) { ctx.fail(ApiException.missing()); return; }
        String path = directory.resolve(filename).toString();
        ctx.vertx().fileSystem().exists(path).onComplete(exists -> {
            if (exists.failed()) ctx.fail(exists.cause());
            else if (!exists.result()) ctx.fail(ApiException.missing());
            else ctx.response().putHeader("Content-Type", contentType(filename.substring(filename.lastIndexOf('.') + 1)))
                    .putHeader("X-Content-Type-Options", "nosniff").putHeader("Cache-Control", "public, max-age=86400")
                    .sendFile(path).onFailure(ctx::fail);
        });
    }

    private static String extension(Buffer buffer) {
        if (buffer.length() >= 24 && buffer.getLong(0) == 0x89504e470d0a1a0aL && buffer.getInt(12) == 0x49484452) return "png";
        if (buffer.length() >= 4 && buffer.getUnsignedByte(0) == 255 && buffer.getUnsignedByte(1) == 216
                && buffer.getUnsignedByte(2) == 255) return "jpg";
        if (buffer.length() >= 16 && buffer.getInt(0) == 0x52494646 && buffer.getInt(8) == 0x57454250) return "webp";
        return null;
    }

    private static String contentType(String extension) { return "image/" + (extension.equals("jpg") ? "jpeg" : extension); }
}
