package io.adminplatform.api;

public final class AuthCommands {
    private AuthCommands() {}

    public record Login(String username, String password, String captchaId, String captchaCode) {}
    public record Refresh(String refreshToken) {}
    public record Client(String ip, String userAgent) {}
    public record Tokens(String tokenType, String accessToken, long accessTokenExpiresIn,
                         String refreshToken, long refreshTokenExpiresIn, String sessionId) {}
    public record AuthenticatedTokens(Tokens tokens, String userId, String username) {}
    public record Identity(Actor actor, String sessionId) implements AuthPrincipal {
        @Override
        public long id() {
            return Long.parseUnsignedLong(actor.id());
        }

        @Override
        public String realm() {
            return "admin";
        }

        @Override
        public String subjectName() {
            return actor.username();
        }

        @Override
        public TenantScope tenantScope() {
            return TenantScope.platform();
        }

        @Override
        public boolean permits(String permission) {
            return actor.permits(permission);
        }
    }
}
