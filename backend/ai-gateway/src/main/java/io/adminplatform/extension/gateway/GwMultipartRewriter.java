package io.adminplatform.extension.gateway;

import io.vertx.core.buffer.Buffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class GwMultipartRewriter {
    private static final Pattern NAME_PATTERN = Pattern.compile("(?i)(?:^|;)\\s*name\\s*=\\s*(?:\"([^\"]*)\"|([^;\\s]+))");
    private static final Pattern FILENAME_PATTERN = Pattern.compile("(?i)(?:^|;)\\s*filename\\s*=");

    record AudioEstimate(int durationMs, boolean estimated) {}

    private final byte[] raw;
    private final String contentType;
    private final String modelCode;
    private final int modelBodyStart;
    private final int modelBodyEnd;
    private final int fileBodyStart;
    private final int fileBodyEnd;

    private GwMultipartRewriter(byte[] raw, String contentType, String modelCode,
                                int modelBodyStart, int modelBodyEnd, int fileBodyStart, int fileBodyEnd) {
        this.raw = raw;
        this.contentType = contentType;
        this.modelCode = modelCode;
        this.modelBodyStart = modelBodyStart;
        this.modelBodyEnd = modelBodyEnd;
        this.fileBodyStart = fileBodyStart;
        this.fileBodyEnd = fileBodyEnd;
    }

    static GwMultipartRewriter parse(String contentType, Buffer body) {
        String boundary = extractBoundary(contentType);
        if (boundary == null || boundary.isBlank()) {
            throw new GwProtocolException(400, "INVALID_REQUEST", "Expected multipart/form-data with boundary");
        }
        byte[] raw = body.getBytes();
        byte[] delimiter = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        int pos = indexOf(raw, delimiter, 0);
        if (pos < 0) {
            throw new GwProtocolException(400, "INVALID_REQUEST", "Malformed multipart body: missing boundary");
        }

        String modelCode = null;
        int modelStart = -1;
        int modelEnd = -1;
        int fileStart = -1;
        int fileEnd = -1;

        while (pos >= 0) {
            int afterDelim = pos + delimiter.length;
            if (afterDelim + 1 < raw.length && raw[afterDelim] == '-' && raw[afterDelim + 1] == '-') {
                break; // closing boundary --boundary--
            }
            int partHeaderStart = skipLineBreak(raw, afterDelim);
            if (partHeaderStart < 0) break;

            int headerEnd = findHeaderEnd(raw, partHeaderStart);
            if (headerEnd < 0) break;

            int bodyStart = skipDoubleLineBreak(raw, headerEnd);
            int nextDelim = indexOf(raw, delimiter, bodyStart);
            if (nextDelim < 0) break;

            int bodyEnd = stripTrailingLineBreak(raw, bodyStart, nextDelim);
            String headers = new String(raw, partHeaderStart, headerEnd - partHeaderStart, StandardCharsets.UTF_8);
            String disposition = contentDisposition(headers);
            if (disposition != null) {
                String name = fieldName(disposition);
                boolean hasFilename = FILENAME_PATTERN.matcher(disposition).find();
                if ("model".equals(name) && !hasFilename && modelStart < 0) {
                    modelStart = bodyStart;
                    modelEnd = bodyEnd;
                    modelCode = new String(raw, bodyStart, bodyEnd - bodyStart, StandardCharsets.UTF_8).strip();
                } else if (hasFilename || "file".equals(name)) {
                    if (fileStart < 0) {
                        fileStart = bodyStart;
                        fileEnd = bodyEnd;
                    }
                }
            }
            pos = nextDelim;
        }
        return new GwMultipartRewriter(raw, contentType, modelCode, modelStart, modelEnd, fileStart, fileEnd);
    }

    String contentType() { return contentType; }
    String modelCode() { return modelCode; }

    Buffer rewriteModel(String targetModel) {
        if (modelBodyStart < 0 || modelBodyEnd < modelBodyStart) {
            throw new GwProtocolException(400, "MODEL_REQUIRED", "A model is required");
        }
        byte[] replacement = targetModel.getBytes(StandardCharsets.UTF_8);
        Buffer out = Buffer.buffer(raw.length - (modelBodyEnd - modelBodyStart) + replacement.length);
        out.appendBytes(raw, 0, modelBodyStart);
        out.appendBytes(replacement);
        out.appendBytes(raw, modelBodyEnd, raw.length - modelBodyEnd);
        return out;
    }

    AudioEstimate estimateAudioDurationMs() {
        if (fileBodyStart < 0 || fileBodyEnd <= fileBodyStart) {
            return new AudioEstimate(0, true);
        }
        int len = fileBodyEnd - fileBodyStart;
        byte[] audio = Arrays.copyOfRange(raw, fileBodyStart, fileBodyEnd);
        Integer wavMs = parseWavPcmDurationMs(audio);
        if (wavMs != null) {
            return new AudioEstimate(wavMs, false);
        }
        int estimatedMs = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, (len * 1000L) / 16_000L));
        return new AudioEstimate(estimatedMs, true);
    }

    static Integer parseWavPcmDurationMs(byte[] audio) {
        if (audio == null || audio.length < 44) return null;
        if (!matchesAscii(audio, 0, "RIFF") || !matchesAscii(audio, 8, "WAVE")) return null;
        int offset = 12;
        long byteRate = 0;
        long dataSize = -1;
        while (offset + 8 <= audio.length) {
            long chunkSize = uint32LE(audio, offset + 4);
            int dataOffset = offset + 8;
            if (matchesAscii(audio, offset, "fmt ") && chunkSize >= 16 && dataOffset + 16 <= audio.length) {
                int channels = uint16LE(audio, dataOffset + 2);
                long sampleRate = uint32LE(audio, dataOffset + 4);
                byteRate = uint32LE(audio, dataOffset + 8);
                int bitsPerSample = uint16LE(audio, dataOffset + 14);
                if (byteRate <= 0 && sampleRate > 0 && channels > 0 && bitsPerSample > 0) {
                    byteRate = sampleRate * channels * bitsPerSample / 8;
                }
            } else if (matchesAscii(audio, offset, "data")) {
                long remaining = Math.max(0, audio.length - dataOffset);
                dataSize = (chunkSize == 0xFFFFFFFFL || chunkSize > remaining) ? remaining : chunkSize;
                break;
            }
            long advance = 8L + chunkSize + (chunkSize & 1L);
            if (advance <= 8 || offset + advance > audio.length) break;
            offset += (int) advance;
        }
        if (byteRate <= 0 || dataSize < 0) return null;
        if (dataSize == 0) return 0;
        return (int) Math.max(1L, Math.min(Integer.MAX_VALUE, Math.round((dataSize * 1000.0) / byteRate)));
    }

    static String extractBoundary(String contentType) {
        if (contentType == null) return null;
        String[] parts = contentType.split(";");
        if (parts.length == 0 || !"multipart/form-data".equalsIgnoreCase(parts[0].strip())) return null;
        for (int i = 1; i < parts.length; i++) {
            String param = parts[i].strip();
            int eq = param.indexOf('=');
            if (eq > 0 && "boundary".equalsIgnoreCase(param.substring(0, eq).strip())) {
                String value = param.substring(eq + 1).strip();
                if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    value = value.substring(1, value.length() - 1);
                }
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    private static String contentDisposition(String headers) {
        for (String line : headers.split("\\r?\\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && "content-disposition".equals(line.substring(0, colon).strip().toLowerCase(Locale.ROOT))) {
                return line.substring(colon + 1).strip();
            }
        }
        return null;
    }

    private static String fieldName(String disposition) {
        Matcher m = NAME_PATTERN.matcher(disposition);
        if (!m.find()) return null;
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private static int indexOf(byte[] haystack, byte[] needle, int from) {
        if (needle.length == 0 || from + needle.length > haystack.length) return -1;
        outer:
        for (int i = Math.max(0, from); i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static int skipLineBreak(byte[] raw, int pos) {
        if (pos + 1 < raw.length && raw[pos] == '\r' && raw[pos + 1] == '\n') return pos + 2;
        if (pos < raw.length && raw[pos] == '\n') return pos + 1;
        return -1;
    }

    private static int findHeaderEnd(byte[] raw, int from) {
        for (int i = from; i < raw.length - 1; i++) {
            if (i + 3 < raw.length && raw[i] == '\r' && raw[i + 1] == '\n' && raw[i + 2] == '\r' && raw[i + 3] == '\n') {
                return i;
            }
            if (raw[i] == '\n' && raw[i + 1] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private static int skipDoubleLineBreak(byte[] raw, int headerEnd) {
        if (headerEnd + 3 < raw.length && raw[headerEnd] == '\r' && raw[headerEnd + 1] == '\n'
                && raw[headerEnd + 2] == '\r' && raw[headerEnd + 3] == '\n') {
            return headerEnd + 4;
        }
        return headerEnd + 2;
    }

    private static int stripTrailingLineBreak(byte[] raw, int bodyStart, int nextDelim) {
        if (nextDelim - 2 >= bodyStart && raw[nextDelim - 2] == '\r' && raw[nextDelim - 1] == '\n') {
            return nextDelim - 2;
        }
        if (nextDelim - 1 >= bodyStart && raw[nextDelim - 1] == '\n') {
            return nextDelim - 1;
        }
        return nextDelim;
    }

    private static boolean matchesAscii(byte[] bytes, int offset, String ascii) {
        if (offset + ascii.length() > bytes.length) return false;
        for (int i = 0; i < ascii.length(); i++) {
            if ((bytes[offset + i] & 0xFF) != ascii.charAt(i)) return false;
        }
        return true;
    }

    private static int uint16LE(byte[] b, int offset) {
        return (b[offset] & 0xFF) | ((b[offset + 1] & 0xFF) << 8);
    }

    private static long uint32LE(byte[] b, int offset) {
        return (b[offset] & 0xFFL)
                | ((b[offset + 1] & 0xFFL) << 8)
                | ((b[offset + 2] & 0xFFL) << 16)
                | ((b[offset + 3] & 0xFFL) << 24);
    }
}
