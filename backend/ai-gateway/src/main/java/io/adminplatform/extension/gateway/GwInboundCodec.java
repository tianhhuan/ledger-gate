package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonObject;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol;

interface GwInboundCodec {
    Protocol protocol();

    CanonicalChatRequest decodeChat(JsonObject body, String modelCode, boolean stream);

    JsonObject encodeChatResponse(CanonicalChatResponse response, String inboundModel);

    default CanonicalEmbeddingRequest decodeEmbedding(JsonObject body, String modelCode) {
        throw new GwProtocolException(400, "UNSUPPORTED_OPERATION", protocol() + " does not support embeddings");
    }

    default JsonObject encodeEmbeddingResponse(CanonicalEmbeddingResponse response, String inboundModel) {
        throw new GwProtocolException(400, "UNSUPPORTED_OPERATION", protocol() + " does not support embeddings");
    }

    default CanonicalImageRequest decodeImage(JsonObject body, String modelCode) {
        throw new GwProtocolException(400, "UNSUPPORTED_OPERATION", protocol() + " does not support image generation");
    }

    default JsonObject encodeImageResponse(CanonicalImageResponse response, String inboundModel) {
        throw new GwProtocolException(400, "UNSUPPORTED_OPERATION", protocol() + " does not support image generation");
    }

    static GwInboundCodec forProtocol(Protocol protocol) {
        return forProtocol(protocol, false);
    }

    static GwInboundCodec forProtocol(Protocol protocol, boolean responsesApi) {
        if (responsesApi) return GwResponsesCodec.INSTANCE;
        return switch (protocol) {
            case OPENAI -> OpenAiInboundCodec.INSTANCE;
            case ANTHROPIC -> AnthropicInboundCodec.INSTANCE;
            case GEMINI -> GeminiInboundCodec.INSTANCE;
        };
    }
}
