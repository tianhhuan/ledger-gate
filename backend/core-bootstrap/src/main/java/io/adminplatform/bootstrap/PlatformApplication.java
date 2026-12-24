package io.adminplatform.bootstrap;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.AuthCommands;
import io.adminplatform.api.DomainEvent;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.api.ModuleRegistry;
import io.adminplatform.api.SseTicketService;
import io.adminplatform.api.TokenAuthenticator;
import io.adminplatform.http.Contract;
import io.adminplatform.http.HttpVerticle;
import io.adminplatform.http.Operations;
import io.adminplatform.http.Readiness;
import io.adminplatform.persistence.AuditConsumer;
import io.adminplatform.persistence.AuditLogRepository;
import io.adminplatform.persistence.ConfigRepository;
import io.adminplatform.persistence.DashboardRepository;
import io.adminplatform.persistence.DeptRepository;
import io.adminplatform.persistence.DictRepository;
import io.adminplatform.persistence.MenuRepository;
import io.adminplatform.persistence.MySqlPools;
import io.adminplatform.persistence.OutboxDispatcher;
import io.adminplatform.persistence.OutboxRepository;
import io.adminplatform.persistence.RoleRepository;
import io.adminplatform.persistence.SchemaBaseline;
import io.adminplatform.persistence.UserRepository;
import io.adminplatform.runtime.AppConfig;
import io.adminplatform.runtime.EventHub;
import io.adminplatform.runtime.Events;
import io.adminplatform.runtime.RuntimeHost;
import io.adminplatform.security.AdminRealmAuthenticator;
import io.adminplatform.security.Authentication;
import io.adminplatform.security.CryptoWorkers;
import io.adminplatform.security.RedisStore;
import io.adminplatform.security.Sessions;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisOptions;
import io.vertx.sqlclient.Pool;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Core platform bootstrapper that wires runtime, persistence, security, HTTP and SPI extensions
 * without depending on any concrete business extension module.
 */
public final class PlatformApplication {
    private static final Logger LOG = LoggerFactory.getLogger(PlatformApplication.class);
    private static final Pattern PERMISSION_PATTERN =
            Pattern.compile("^[a-z][a-z0-9-]*:[a-z][a-z0-9-]*:[a-z][a-z0-9-]*$");

    private PlatformApplication() {}

    public static Future<Running> start(AppConfig config) {
        var providers = ServiceLoader.load(AdminExtension.class).stream().map(ServiceLoader.Provider::get).toList();
        return start(config, providers);
    }

    public static Future<Running> start(AppConfig config, List<AdminExtension> extensions) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(extensions, "extensions");
        var modules = new ModuleRegistry(extensions, config.enabledExtensionFlags());
        var plugins = resolveExtensions(config.enabledExtensionFlags(), extensions);
        var contractResources = plugins.stream()
                .map(AdminExtension::contractResources)
                .filter(Objects::nonNull)
                .flatMap(List::stream)
                .toList();
        var contract = Contract.load(contractResources);
        if (config.http().instances() > 1 && config.http().port() == 0)
            throw new IllegalArgumentException("HTTP_PORT must be explicit when HTTP_INSTANCES exceeds one");
        var runtime = new RuntimeHost(config.http().instances());
        var vertx = runtime.vertx();
        var pool = MySqlPools.create(vertx, config.database());
        var outboxRepository = new OutboxRepository(pool);
        var extensionSettings = new HashMap<>(config.extensionSettings());
        extensionSettings.put("REDIS_KEY_PREFIX", config.security().redisPrefix());
        var extensionContext = new ExtensionContext(extensionSettings);
        extensionContext.registerService(ModuleRegistry.class, modules);
        extensionContext.registerService(Vertx.class, vertx);
        extensionContext.registerService(Pool.class, pool);
        extensionContext.registerService(OutboxRepository.class, outboxRepository);
        var redisOptions = new RedisOptions().setConnectionString(config.security().redisUri())
                .setMaxPoolSize(config.security().redisPoolSize())
                .setMaxPoolWaiting(config.security().redisPoolMaxWaiting());
        var redis = Redis.createClient(vertx, redisOptions);
        extensionContext.registerService(Redis.class, redis);
        var store = new RedisStore(redis, config.security().redisPrefix());
        var workers = new CryptoWorkers(config.security().workers(), config.security().workerQueue(), config.security().bcryptCost());
        var users = new UserRepository(pool, vertx.eventBus(), modules);
        var configs = new ConfigRepository(pool);
        var sessions = new Sessions(store, config.security().singleSession());
        var auth = new Authentication(vertx, config.security(), store, sessions, users, configs::authenticationSettings, workers);
        extensionContext.registerService(TokenAuthenticator.class, auth::authenticate);
        extensionContext.registerAuthenticator(new AdminRealmAuthenticator(auth));
        extensionContext.registerService(SseTicketService.class, new SseTicketService() {
            @Override
            public Future<JsonObject> issueTicket(AuthCommands.Identity identity, String purpose) {
                return auth.ticket(identity, purpose);
            }

            @Override
            public Future<AuthCommands.Identity> verifySession(String sessionId, String requiredPermission) {
                return auth.streamIdentity(sessionId, requiredPermission);
            }
        });
        List<AdminExtension.Route> routes;
        Map<String, Function<RoutingContext, Future<?>>> contractHandlers;
        OutboxDispatcher outboxDispatcher;
        try {
            plugins.forEach(extension -> extension.registerServices(extensionContext));
            plugins.forEach(extension -> extension.initialize(extensionContext));
            routes = routes(plugins, contract);
            contractHandlers = contractHandlers(plugins, contract);
            outboxDispatcher = OutboxDispatcher.fromContext(vertx, outboxRepository, extensionContext);
        } catch (RuntimeException failure) {
            workers.close();
            return stopExtensions(plugins).eventually(pool::close).eventually(redis::close).eventually(runtime::close)
                    .compose(ignored -> Future.failedFuture(failure), cleanup -> {
                        failure.addSuppressed(cleanup);
                        return Future.failedFuture(failure);
                    });
        }
        var hub = new EventHub(config.eventCapacity());
        var events = new Events(vertx);
        var consumer = vertx.eventBus().<JsonObject>localConsumer(Events.ADDRESS, message -> {
            JsonObject event = message.body();
            hub.accept(new DomainEvent(event.getString("id"), event.getString("type"), event.getString("occurredAt"),
                    event.getJsonObject("data")));
        });
        var listenerConsumers = plugins.stream().flatMap(extension -> extension.listeners().stream())
                .map(listener -> vertx.eventBus().<JsonObject>localConsumer(Events.ADDRESS, message -> listener.handle(message.body().copy())))
                .toList();
        var audit = new AuditLogRepository(pool);
        var auditConsumer = new AuditConsumer(vertx, audit);
        var readiness = new Readiness(new SchemaBaseline(pool), store);
        var operations = new Operations(users, new RoleRepository(pool), new MenuRepository(pool), new DeptRepository(pool),
                new DictRepository(pool), configs, audit, new DashboardRepository(pool), auth, sessions, workers, hub, readiness, modules);
        var registered = new ArrayList<Future<?>>();
        registered.add(consumer.completion());
        registered.add(auditConsumer.ready());
        listenerConsumers.forEach(listener -> registered.add(listener.completion()));
        return Future.all(registered).compose(ignored -> readiness.verify().recover(failure -> {
            LOG.warn("Starting in an unready state: {}", failure.getMessage());
            return Future.succeededFuture();
        })).compose(ignored -> vertx.deployVerticle(() -> new HttpVerticle(config.http(), contract, operations, events,
                        routes, contractHandlers, plugins, extensionContext),
                        new DeploymentOptions().setInstances(config.http().instances())))
                .map(deployment -> {
                    outboxDispatcher.start();
                    return new Running(() -> {
                        var closed = Promise.<Void>promise();
                        vertx.undeploy(deployment).eventually(outboxDispatcher::stop)
                                .eventually(() -> stopExtensions(plugins)).eventually(auditConsumer::close)
                                .eventually(() -> Future.join(pool.close(), redis.close()))
                                .onComplete(cleanup -> {
                                    workers.close();
                                    // Complete outside the event loop being shut down.
                                    Thread.ofVirtual().start(() -> runtime.close().onComplete(stopped -> {
                                        if (cleanup.failed()) closed.fail(cleanup.cause());
                                        else closed.handle(stopped);
                                    }));
                                });
                        return closed.future();
                    });
                }).recover(failure -> {
                    workers.close();
                    var closed = Promise.<Void>promise();
                    return outboxDispatcher.stop().eventually(() -> stopExtensions(plugins)).eventually(auditConsumer::close)
                            .eventually(() -> Future.join(pool.close(), redis.close()))
                            .eventually(() -> {
                                Thread.ofVirtual().start(() -> runtime.close().onComplete(closed));
                                return closed.future();
                            }).transform(cleanup -> {
                                if (cleanup.failed()) failure.addSuppressed(cleanup.cause());
                                return Future.failedFuture(failure);
                            });
                });
    }

    public static List<AdminExtension> resolveExtensions(Set<String> enabledFlags, List<AdminExtension> extensions) {
        return extensions.stream()
                .filter(extension -> {
                    String flag = extension.enableFlag();
                    return flag == null || enabledFlags.contains(flag);
                })
                .sorted(Comparator.comparingInt(AdminExtension::order)
                        .thenComparing(extension -> extension.getClass().getName()))
                .toList();
    }

    public static Future<Void> stopExtensions(List<AdminExtension> extensions) {
        return Future.join(extensions.reversed().stream()
                .map(extension -> Future.succeededFuture().compose(ignored -> extension.stop())).toList()).mapEmpty();
    }

    private static Map<String, Function<RoutingContext, Future<?>>> contractHandlers(
            List<AdminExtension> extensions, Contract contract) {
        var operationIds = new HashSet<String>();
        contract.operations().stream().filter(Contract.Operation::extension).map(Contract.Operation::id).forEach(operationIds::add);
        var handlers = new HashMap<String, Function<RoutingContext, Future<?>>>();
        for (AdminExtension extension : extensions) {
            extension.contractHandlers().forEach((id, handler) -> {
                if (!operationIds.contains(id) || handler == null || handlers.putIfAbsent(id, handler) != null)
                    throw new IllegalArgumentException("Invalid or duplicate extension operation " + id);
            });
        }
        return Map.copyOf(handlers);
    }

    private static List<AdminExtension.Route> routes(List<AdminExtension> extensions, Contract contract) {
        var permissions = new HashSet<String>();
        contract.operations().stream().filter(op -> !op.extension()).map(Contract.Operation::permission).filter(Objects::nonNull).forEach(permissions::add);
        for (AdminExtension extension : extensions) {
            for (String permission : extension.permissions()) {
                if (permission == null || permission.length() > 128 || !PERMISSION_PATTERN.matcher(permission).matches())
                    throw new IllegalArgumentException("Invalid extension permission " + permission);
                permissions.add(permission);
            }
        }
        var routes = new HashSet<String>();
        var declared = extensions.stream().flatMap(extension -> extension.routes().stream()).toList();
        for (var route : declared) {
            if (route.method() == null || route.handler() == null || route.path() == null
                    || !route.path().matches("/api/v1/extensions/[A-Za-z0-9_./:-]+")
                    || route.permission() != null && !permissions.contains(route.permission())
                    || !routes.add(route.method() + " " + route.path().replaceAll(":[A-Za-z0-9_]+", ":")))
                throw new IllegalArgumentException("Invalid or duplicate extension route " + route.path());
        }
        return declared.stream().sorted(Comparator.comparing(route -> route.path().contains(":"))).toList();
    }

    public static final class Running {
        private final Supplier<Future<Void>> stop;
        private Future<Void> closed;

        private Running(Supplier<Future<Void>> stop) { this.stop = stop; }

        public synchronized Future<Void> close() {
            if (closed == null) closed = stop.get();
            return closed;
        }
    }
}
