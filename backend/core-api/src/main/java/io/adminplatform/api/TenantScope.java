package io.adminplatform.api;

/**
 * Immutable tenant and merchant scope carried across asynchronous Vert.x handlers via {@code RoutingContext}.
 */
public record TenantScope(long tenantId, Long merchantId, String channel) {
    public static TenantScope platform() {
        return new TenantScope(0L, null, "platform");
    }

    public static TenantScope singleMerchant(long merchantId, String channel) {
        return new TenantScope(0L, merchantId, channel);
    }

    public static TenantScope tenant(long tenantId, Long merchantId, String channel) {
        return new TenantScope(tenantId, merchantId, channel);
    }
}
