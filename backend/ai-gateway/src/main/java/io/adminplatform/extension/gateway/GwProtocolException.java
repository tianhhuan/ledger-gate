package io.adminplatform.extension.gateway;

final class GwProtocolException extends RuntimeException {
    final int status;
    final String code;

    GwProtocolException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }
}
