package io.adminplatform.extension.gateway;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import java.util.List;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;

interface GwUpstreamAdapter {
    Protocol protocol();

    boolean supports(RouteType type);

    String upstreamPath(RouteType type, String upstreamModel, boolean stream, String inboundQuery);

    JsonObject encodeChatRequest(CanonicalChatRequest request, Target target, Route route);

    CanonicalChatResponse decodeChatResponse(JsonObject body, String upstreamModel);

    StreamDecoder newStreamDecoder(String upstreamModel);

    default JsonObject encodeEmbeddingRequest(CanonicalEmbeddingRequest request, Target target) {
        throw new GwProtocolException(400, "UNSUPPORTED_TARGET_PROTOCOL", protocol() + " does not support EMBEDDING");
    }

    default CanonicalEmbeddingResponse decodeEmbeddingResponse(JsonObject body, String upstreamModel) {
        throw new GwProtocolException(400, "UNSUPPORTED_TARGET_PROTOCOL", protocol() + " does not support EMBEDDING");
    }

    default JsonObject encodeImageRequest(CanonicalImageRequest request, Target target) {
        throw new GwProtocolException(400, "UNSUPPORTED_TARGET_PROTOCOL", protocol() + " does not support IMAGE");
    }

    default CanonicalImageResponse decodeImageResponse(JsonObject body, String upstreamModel) {
        throw new GwProtocolException(400, "UNSUPPORTED_TARGET_PROTOCOL", protocol() + " does not support IMAGE");
    }

    interface StreamDecoder {
        List<CanonicalStreamEvent> accept(Buffer chunk);

        List<CanonicalStreamEvent> finish();
    }

    static GwUpstreamAdapter forProtocol(Protocol protocol) {
        return switch (protocol) {
            case OPENAI -> OpenAiUpstreamAdapter.INSTANCE;
            case ANTHROPIC -> AnthropicUpstreamAdapter.INSTANCE;
            case GEMINI -> GeminiUpstreamAdapter.INSTANCE;
        };
    }
}
