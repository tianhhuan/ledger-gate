package io.adminplatform.api;

public final class ApiException extends RuntimeException {
    private final int status;
    private final String code;
    private final String field;

    public ApiException(int status, String code, String message) {
        this(status, code, message, null);
    }

    private ApiException(int status, String code, String message, String field) {
        super(message);
        this.status = status;
        this.code = code;
        this.field = field;
    }

    public int status() { return status; }
    public String code() { return code; }
    public String field() { return field; }

    public static ApiException invalid(String field, String message) {
        return new ApiException(400, "VALIDATION_FAILED", message, field);
    }

    public static ApiException unprocessable(String field, String message) {
        return unprocessable(field, "LEDGER_INVALID_ARGUMENT", message);
    }

    public static ApiException unprocessable(String field, String code, String message) {
        return new ApiException(422, code, message, field);
    }

    public static ApiException unauthorized() {
        return new ApiException(401, "UNAUTHORIZED", "Invalid credentials or session");
    }

    public static ApiException forbidden() {
        return new ApiException(403, "FORBIDDEN", "Operation exceeds the current authorization");
    }

    public static ApiException missing() {
        return new ApiException(404, "NOT_FOUND", "Resource not found");
    }

    public static ApiException conflict(String message) {
        return new ApiException(409, "CONFLICT", message);
    }
}
