package io.adminplatform.extension.gateway;

import io.vertx.ext.web.RoutingContext;
import java.util.ArrayList;
import java.util.List;

final class GwClientIpResolver {
    static final String SETTING = "APP_AI_GATEWAY_EXTENSION_TRUSTED_PROXIES";

    private final List<GwCidr> trusted;

    GwClientIpResolver(String config) {
        var cidrs = new ArrayList<GwCidr>();
        if (!config.isEmpty()) {
            for (String value : config.split(",", -1)) {
                try {
                    cidrs.add(GwCidr.parse(value.trim()));
                } catch (IllegalArgumentException invalid) {
                    throw new IllegalArgumentException("Invalid CIDR in " + SETTING + " at position " + (cidrs.size() + 1), invalid);
                }
            }
        }
        trusted = List.copyOf(cidrs);
    }

    byte[] resolve(RoutingContext ctx) {
        var remote = ctx.request().remoteAddress();
        byte[] peer = GwCidr.address(remote == null ? null : remote.hostAddress());
        if (!matches(trusted, peer)) return peer;
        var headers = ctx.request().headers();
        return forwarded(peer, headers.getAll("X-Forwarded-For"), headers.get("X-Real-IP"));
    }

    byte[] resolve(String peerIp, List<String> forwardedFor, String realIp) {
        byte[] peer = GwCidr.address(peerIp);
        return matches(trusted, peer) ? forwarded(peer, forwardedFor, realIp) : peer;
    }

    private byte[] forwarded(byte[] peer, List<String> forwardedFor, String realIp) {
        if (forwardedFor.stream().allMatch(String::isBlank)) {
            byte[] real = GwCidr.address(realIp == null ? null : realIp.trim());
            return real == null ? peer : real;
        }
        byte[] leftmost = peer;
        for (int i = forwardedFor.size() - 1; i >= 0; i--) {
            String header = forwardedFor.get(i);
            int end = header.length();
            do {
                int comma = header.lastIndexOf(',', end - 1);
                byte[] candidate = GwCidr.address(header.substring(comma + 1, end).trim());
                if (candidate == null) return peer;
                if (!matches(trusted, candidate)) return candidate;
                leftmost = candidate;
                end = comma;
            } while (end >= 0);
        }
        return leftmost;
    }

    static boolean matches(List<GwCidr> cidrs, byte[] address) {
        for (int i = 0; i < cidrs.size(); i++) {
            if (cidrs.get(i).matches(address)) return true;
        }
        return false;
    }
}
