package io.adminplatform.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

public record AppConfig(Http http, Database database, Security security, int eventCapacity,
                        Set<String> enabledExtensionFlags, Map<String, String> extensionSettings) {
    public AppConfig {
        enabledExtensionFlags = Set.copyOf(enabledExtensionFlags);
        extensionSettings = Map.copyOf(extensionSettings);
    }

    public AppConfig(Http http, Database database, Security security, int eventCapacity) {
        this(http, database, security, eventCapacity, Set.of());
    }

    public AppConfig(Http http, Database database, Security security, int eventCapacity, Set<String> enabledExtensionFlags) {
        this(http, database, security, eventCapacity, enabledExtensionFlags, Map.of());
    }

    public record Http(String host, int port, int instances, long timeoutMs, Path avatarDir, String corsOrigin) {}
    public record Database(String host, int port, String database, String user, String password, int poolSize,
                           String sslMode) {
        public Database(String host, int port, String database, String user, String password, int poolSize) {
            this(host, port, database, user, password, poolSize, "PREFERRED");
        }
    }
    public record Security(String redisUri, String redisPrefix, String jwtSecret, boolean singleSession,
                           int workers, int workerQueue, int bcryptCost,
                           int redisPoolSize, int redisPoolMaxWaiting) {
        public Security(String redisUri, String redisPrefix, String jwtSecret, boolean singleSession,
                        int workers, int workerQueue, int bcryptCost) {
            this(redisUri, redisPrefix, jwtSecret, singleSession, workers, workerQueue, bcryptCost, 6, 24);
        }
    }

    public static AppConfig load() throws IOException {
        var values = new HashMap<String, String>();
        Path dotenv = Path.of(System.getenv().getOrDefault("APP_ENV_FILE", ".env"));
        if (Files.isRegularFile(dotenv)) {
            for (String line : Files.readAllLines(dotenv)) {
                String entry = line.strip();
                if (entry.isEmpty() || entry.startsWith("#")) continue;
                if (entry.startsWith("export ")) entry = entry.substring(7).stripLeading();
                int separator = entry.indexOf('=');
                if (separator < 1) throw new IllegalArgumentException("Malformed .env entry");
                String value = entry.substring(separator + 1).strip();
                if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
                    value = value.substring(1, value.length() - 1);
                }
                values.put(entry.substring(0, separator).strip(), value);
            }
        }
        values.putAll(System.getenv());
        return from(values);
    }

    public static AppConfig from(Map<String, String> values) {
        String jwt = required(values, "APP_JWT_SECRET");
        if (jwt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 32)
            throw new IllegalArgumentException("APP_JWT_SECRET must contain at least 32 bytes");
        String redis = required(values, "REDIS_URL");
        var uri = java.net.URI.create(redis);
        if (!("redis".equals(uri.getScheme()) || "rediss".equals(uri.getScheme())) || uri.getHost() == null)
            throw new IllegalArgumentException("REDIS_URL must be a Redis URI");
        String prefix = values.getOrDefault("REDIS_KEY_PREFIX", "admin-platform:");
        if (!prefix.matches("[A-Za-z0-9:_-]{1,100}")) throw new IllegalArgumentException("Invalid REDIS_KEY_PREFIX");
        String single = values.getOrDefault("AUTH_SINGLE_SESSION", "false");
        if (!single.equals("true") && !single.equals("false")) throw new IllegalArgumentException("Invalid AUTH_SINGLE_SESSION");
        var extensionFlags = values.entrySet().stream()
                .filter(entry -> entry.getKey().matches("APP_[A-Z0-9_]+_EXTENSION_ENABLED"))
                .filter(entry -> "true".equals(entry.getValue()))
                .map(Map.Entry::getKey)
                .collect(Collectors.toUnmodifiableSet());
        return new AppConfig(
                new Http(values.getOrDefault("HTTP_HOST", "0.0.0.0"), number(values, "HTTP_PORT", 8080, 0, 65535),
                        number(values, "HTTP_INSTANCES", 1, 1, 64),
                        number(values, "HTTP_TIMEOUT_MS", 10000, 1, 120000),
                        Path.of(values.getOrDefault("AVATAR_DIR", "data/avatars")),
                        values.getOrDefault("CORS_ORIGIN", "")),
                new Database(required(values, "MYSQL_HOST"), number(values, "MYSQL_PORT", 3306, 1, 65535),
                        required(values, "MYSQL_DATABASE"), required(values, "MYSQL_USER"),
                        required(values, "MYSQL_PASSWORD"), number(values, "MYSQL_POOL_SIZE", 12, 1, 128),
                        values.getOrDefault("MYSQL_SSL_MODE", "PREFERRED")),
                new Security(redis, prefix, jwt, Boolean.parseBoolean(single),
                        number(values, "AUTH_WORKERS", 4, 1, 32), number(values, "AUTH_WORKER_QUEUE", 32, 1, 512),
                        number(values, "AUTH_BCRYPT_COST", 12, 4, 15),
                        number(values, "REDIS_POOL_SIZE", 6, 1, Integer.MAX_VALUE),
                        number(values, "REDIS_POOL_MAX_WAITING", 24, 0, Integer.MAX_VALUE)),
                number(values, "EVENT_CAPACITY", 1024, 1, 20000), extensionFlags,
                values.entrySet().stream().filter(entry -> (entry.getKey().matches("APP_[A-Z0-9_]+_EXTENSION_[A-Z0-9_]+")
                        && !entry.getKey().endsWith("_ENABLED"))
                        || entry.getKey().matches("OUTBOX_[A-Z0-9_]+")
                        || entry.getKey().matches("APP_MODULE_[A-Z0-9_]+"))
                        .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue)));
    }

    private static String required(Map<String, String> values, String key) {
        String value = values.get(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }

    private static int number(Map<String, String> values, String key, int fallback, int min, int max) {
        int value;
        try { value = Integer.parseInt(values.getOrDefault(key, Integer.toString(fallback))); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("Invalid " + key); }
        if (value < min || value > max) throw new IllegalArgumentException("Out of range " + key);
        return value;
    }
}
