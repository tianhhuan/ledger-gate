package io.adminplatform.extension.gateway;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import java.util.Map;

public interface CrossProtocolGatewayPipeline {
    Future<Void> execute(Request request);

    record Request(RoutingContext context, String inboundProtocol, String upstreamProtocol, String baseUrl,
                   String upstreamModel, String upstreamApiKey, Map<String, String> defaultHeaders,
                   int timeoutMs, JsonObject body, boolean stream) {
        @Override public String toString() {
            return "Request[inboundProtocol=" + inboundProtocol + ", upstreamProtocol=" + upstreamProtocol + "]";
        }
    }

    static CrossProtocolGatewayPipeline unsupported() {
        return request -> Future.failedFuture(new UnsupportedOperationException("Cross-protocol conversion is unavailable"));
    }
}
