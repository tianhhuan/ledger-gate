package io.adminplatform.api;

import io.vertx.core.Future;
import io.vertx.ext.web.RoutingContext;

/**
 * Pluggable authenticator bound to a specific OpenAPI security scheme name.
 */
public interface RealmAuthenticator {
    /** OpenAPI security scheme name handled by this authenticator (e.g. "bearerAuth", "MallBearerAuth"). */
    String scheme();

    /** Authenticates a request using the extracted bearer token. */
    Future<AuthPrincipal> authenticate(RoutingContext ctx, String bearerToken);
}
