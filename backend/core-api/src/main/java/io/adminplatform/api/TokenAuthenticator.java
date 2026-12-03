package io.adminplatform.api;

import io.adminplatform.api.AuthCommands.Identity;
import io.vertx.core.Future;

@FunctionalInterface
public interface TokenAuthenticator {
    Future<Identity> authenticate(String token);
}
