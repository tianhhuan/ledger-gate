package io.adminplatform.extension.gateway;

import io.adminplatform.infra.RedisScript;

final class GwScripts {
    static final RedisScript PREFLIGHT = RedisScript.fromResource(GwScripts.class, "/gw-preflight.lua");
    static final RedisScript MEDIA_PREFLIGHT = RedisScript.fromResource(GwScripts.class, "/gw-media-preflight.lua");
    static final RedisScript MEDIA_RELEASE = RedisScript.fromResource(GwScripts.class, "/gw-media-release.lua");
    static final RedisScript CONCURRENCY_ACQUIRE = RedisScript.fromResource(GwScripts.class, "/infra-concurrency-acquire.lua");
    static final RedisScript CONCURRENCY_RELEASE = RedisScript.fromResource(GwScripts.class, "/infra-concurrency-release.lua");
    static final RedisScript USAGE_RECORD = RedisScript.fromResource(GwScripts.class, "/gw-usage-record.lua");
    static final RedisScript UNLOCK = RedisScript.of("gw-unlock",
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end");

    private GwScripts() {}
}
