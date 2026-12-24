package io.adminplatform.security;

import io.adminplatform.api.ApiException;
import io.adminplatform.api.AuthCommands.AuthenticatedTokens;
import io.adminplatform.api.AuthCommands.Client;
import io.adminplatform.api.AuthCommands.Identity;
import io.adminplatform.api.AuthCommands.Login;
import io.adminplatform.api.AuthCommands.Refresh;
import io.adminplatform.api.AuthCommands.Tokens;
import io.adminplatform.api.IdentityDirectory;
import io.adminplatform.runtime.AppConfig;
import io.adminplatform.infra.RedisScript;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.JWTOptions;
import io.vertx.ext.auth.PubSecKeyOptions;
import io.vertx.ext.auth.authentication.TokenCredentials;
import io.vertx.ext.auth.jwt.JWTAuth;
import io.vertx.ext.auth.jwt.JWTAuthOptions;
import io.vertx.redis.client.Command;
import java.math.BigDecimal;
import java.util.Base64;
import java.util.List;
import java.util.function.Supplier;

public final class Authentication {
    private static final String ISSUER = "admin-platform";
    private static final String ALGORITHM = "HS256";
    private static final String DUMMY_HASH = "$2b$12$PxGvV8xZOc/Kx7T6CzCSAudGaLHL2wcn.MRzgqg3Rj.WgkA8gR.3G";
    private static final int TICKET_TTL = 30;
    private static final RedisScript TAKE_TICKET = RedisScript.of("auth-take-ticket", """
            if redis.call('GET', KEYS[1]) ~= ARGV[1] or redis.call('EXISTS', KEYS[2]) == 0 then return 0 end
            return redis.call('DEL', KEYS[1])
            """);

    private final JWTAuth jwt;
    private final Sessions sessions;
    private final IdentityDirectory directory;
    private final Supplier<Future<JsonObject>> settings;
    private final ActorSnapshots actors;
    private final LoginGuards guards;
    private final RedisStore redis;
    private final CryptoWorkers workers;

    public Authentication(Vertx vertx, AppConfig.Security config, RedisStore redis, Sessions sessions,
                          IdentityDirectory directory, Supplier<Future<JsonObject>> settings, CryptoWorkers workers) {
        jwt = JWTAuth.create(vertx, new JWTAuthOptions().addPubSecKey(new PubSecKeyOptions()
                .setAlgorithm(ALGORITHM).setBuffer(Buffer.buffer(config.jwtSecret()))));
        this.sessions = sessions;
        this.directory = directory;
        this.settings = settings;
        this.redis = redis;
        this.workers = workers;
        actors = new ActorSnapshots(directory, redis);
        guards = new LoginGuards(redis, workers);
    }

    public Future<JsonObject> captcha(String ip) {
        return settings.get().compose(config -> guards.captcha(captchaEnabled(config), ip));
    }

    public Future<AuthenticatedTokens> login(Login command, Client client) {
        return guards.loginLimit(client.ip(), command.username()).compose(ignored -> settings.get()).compose(config -> {
            Future<Void> challenge = captchaEnabled(config) ? guards.consume(command.captchaId(), command.captchaCode())
                    : Future.succeededFuture();
            return challenge.compose(ignored -> directory.credentials(command.username())).compose(account -> {
                Future<Void> limited = account == null ? Future.succeededFuture() : guards.limit("login-account", account.id(), 10);
                return limited.compose(ignored -> workers.check(command.password(), account == null ? DUMMY_HASH : account.hash()))
                        .compose(valid -> {
                            if (!valid || account == null || !account.enabled()) throw ApiException.unauthorized();
                            return directory.activeVersion(account.id());
                        }).compose(version -> {
                            if (!account.authVersion().equals(version)) throw ApiException.unauthorized();
                            int ttl = ttl(config, "auth.session.ttl.seconds", 28800);
                            String sid = Secrets.random();
                            String refresh = sign("refresh", sid, account.id(), version, ttl);
                            return sessions.create(sid, account, client, refresh, ttl).compose(session ->
                                    directory.activeVersion(account.id()).compose(current -> {
                                        if (!version.equals(current))
                                            return sessions.revoke(sid).compose(revoked -> Future.failedFuture(ApiException.unauthorized()));
                                        return Future.succeededFuture(new AuthenticatedTokens(issue(session, refresh, config),
                                                account.id(), account.username()));
                                    }));
                        });
            });
        });
    }

    public Future<AuthenticatedTokens> refresh(Refresh command, String ip) {
        return guards.limit("refresh-ip", ip, 60).compose(ignored -> claims(command.refreshToken(), "refresh"))
                .compose(claims -> resolve(claims, false)).compose(identity ->
                        guards.limit("refresh-user", identity.actor().id(), 60).compose(ignored -> settings.get())
                                .compose(config -> sessions.read(identity.sessionId(), false).compose(session -> {
                                    if (session == null) throw ApiException.unauthorized();
                                    String next = sign("refresh", session.sessionId(), session.userId(), session.version(), remaining(session));
                                    return sessions.rotate(session.sessionId(), command.refreshToken(), next).map(rotated -> {
                                        if (rotated == null) throw ApiException.unauthorized();
                                        return new AuthenticatedTokens(issue(rotated, next, config),
                                                identity.actor().id(), identity.actor().username());
                                    });
                                })));
    }

    public Future<Identity> authenticate(String token) {
        return claims(token, "access").compose(claims -> resolve(claims, true));
    }

    public Future<Identity> streamIdentity(String sid) {
        return streamIdentity(sid, "sys:event:stream");
    }

    public Future<Identity> streamIdentity(String sid, String requiredPermission) {
        return sessions.read(sid, false).compose(session -> {
            if (session == null) throw ApiException.unauthorized();
            return actors.get(session).map(actor -> {
                if (requiredPermission != null && !actor.permits(requiredPermission)) throw ApiException.forbidden();
                return new Identity(actor, sid);
            });
        });
    }

    public Future<JsonObject> ticket(Identity identity) {
        return ticket(identity, "sys:event:stream");
    }

    public Future<JsonObject> ticket(Identity identity, String purpose) {
        String ticket = Secrets.random();
        return guards.limit("ticket", identity.actor().id(), 30).compose(ignored ->
                redis.send(Command.SET, redis.key(ticketKey(ticket, purpose)), identity.sessionId(),
                        "EX", Integer.toString(TICKET_TTL))).map(ignored -> new JsonObject()
                .put("ticket", ticket).put("expiresIn", TICKET_TTL));
    }

    public Future<Identity> consumeTicket(String ticket) {
        return consumeTicket(ticket, "sys:event:stream");
    }

    public Future<Identity> consumeTicket(String ticket, String requiredPermission) {
        String key = ticketKey(ticket, requiredPermission);
        return redis.send(Command.GET, redis.key(key)).compose(value -> {
            if (value == null) throw ApiException.unauthorized();
            String sid = value.toString();
            return streamIdentity(sid, requiredPermission).compose(identity ->
                    redis.eval(TAKE_TICKET, List.of(key, "session:" + sid), sid).map(consumed -> {
                        if (consumed.toInteger() != 1) throw ApiException.unauthorized();
                        return identity;
                    }));
        });
    }

    private static String ticketKey(String ticket, String purpose) {
        String digest = Secrets.digest(ticket);
        return purpose == null || purpose.isBlank() || "sys:event:stream".equals(purpose)
                ? "ticket:" + digest
                : "ticket:" + purpose + ":" + digest;
    }

    public <T> Future<T> changeRbac(Supplier<Future<T>> mutation) { return actors.change(mutation); }

    private Future<Identity> resolve(JsonObject claims, boolean touch) {
        String sid = claims.getString("sid");
        return sessions.read(sid, touch).compose(session -> {
            if (session == null || !session.userId().equals(claims.getString("sub"))
                    || !session.version().equals(claims.getString("ver"))) throw ApiException.unauthorized();
            return actors.get(session).map(actor -> new Identity(actor, sid));
        });
    }

    private static boolean captchaEnabled(JsonObject config) {
        return "true".equals(config.getString("auth.captcha.enabled", "true"));
    }

    private static int ttl(JsonObject config, String key, int fallback) {
        try {
            BigDecimal seconds = new BigDecimal(config.getString(key, Integer.toString(fallback)));
            return seconds.max(BigDecimal.ONE).min(BigDecimal.valueOf(Integer.MAX_VALUE)).intValue();
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }

    private static int remaining(Sessions.Session session) {
        long seconds = session.expires() / 1000 - System.currentTimeMillis() / 1000;
        if (seconds <= 0) throw ApiException.unauthorized();
        return (int) seconds;
    }

    private Tokens issue(Sessions.Session session, String refresh, JsonObject settings) {
        int remaining = remaining(session);
        int accessTtl = Math.min(remaining, ttl(settings, "auth.access.ttl.seconds", 900));
        String access = sign("access", session.sessionId(), session.userId(), session.version(), accessTtl);
        return new Tokens("Bearer", access, accessTtl, refresh, remaining, session.sessionId());
    }

    private String sign(String type, String sid, String user, String version, int ttl) {
        return jwt.generateToken(new JsonObject().put("kind", type).put("sid", sid).put("ver", version)
                        .put("jti", Secrets.random()), new JWTOptions().setAlgorithm(ALGORITHM).setIssuer(ISSUER)
                        .setSubject(user).setExpiresInSeconds(ttl));
    }

    private Future<JsonObject> claims(String token, String kind) {
        try {
            if (token == null || token.length() > 8192) throw ApiException.unauthorized();
            String[] parts = token.split("\\.", -1);
            if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty())
                throw ApiException.unauthorized();
            var header = Buffer.buffer(Base64.getUrlDecoder().decode(parts[0])).toJsonObject();
            if (!ALGORITHM.equals(header.getString("alg")) || header.containsKey("crit")
                    || header.containsKey("jku") || header.containsKey("jwk")) throw ApiException.unauthorized();
        } catch (RuntimeException invalid) {
            return Future.failedFuture(ApiException.unauthorized());
        }
        return jwt.authenticate(new TokenCredentials(token)).map(user -> {
            var claims = user.attributes().getJsonObject("accessToken");
            if (claims == null || !ISSUER.equals(claims.getString("iss")) || !kind.equals(claims.getString("kind"))
                    || claims.getString("sid") == null || !claims.getString("sid").matches("[A-Za-z0-9_-]{43}")
                    || claims.getLong("exp", 0L) <= System.currentTimeMillis() / 1000
                    || claims.getString("sub") == null || claims.getString("ver") == null) throw ApiException.unauthorized();
            return claims;
        }).recover(ignored -> Future.failedFuture(ApiException.unauthorized()));
    }
}
