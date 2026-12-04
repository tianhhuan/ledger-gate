package io.adminplatform.security;

import io.adminplatform.api.AuthPrincipal;
import io.adminplatform.api.RealmAuthenticator;
import io.vertx.core.Future;
import io.vertx.ext.web.RoutingContext;
import java.util.Objects;

/**
 * Default {@link RealmAuthenticator} for admin bearer tokens using {@link Authentication}.
 */
public final class AdminRealmAuthenticator implements RealmAuthenticator {
    public static final String SCHEME = "bearerAuth";
    private final Authentication authentication;

    public AdminRealmAuthenticator(Authentication authentication) {
        this.authentication = Objects.requireNonNull(authentication, "authentication");
    }

    @Override
    public String scheme() {
        return SCHEME;
    }

    @Override
    public Future<AuthPrincipal> authenticate(RoutingContext ctx, String bearerToken) {
        return authentication.authenticate(bearerToken).map(identity -> identity);
    }
}
