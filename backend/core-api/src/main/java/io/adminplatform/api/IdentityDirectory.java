package io.adminplatform.api;

import io.vertx.core.Future;

public interface IdentityDirectory {
    record Credentials(String id, String username, String hash, String authVersion, boolean enabled) {}

    Future<Credentials> credentials(String username);
    Future<String> activeVersion(String id);
    Future<Actor> actor(String id);
}
