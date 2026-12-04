package io.adminplatform.api;

/**
 * Realm-agnostic authenticated principal exposed to gateway routing, permission checks, and audit logging.
 */
public interface AuthPrincipal {
    long id();

    String realm();

    String subjectName();

    String sessionId();

    TenantScope tenantScope();

    boolean permits(String permission);
}
