package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;

final class GwPricingCalculator {
    private static final BigInteger MILLION = BigInteger.valueOf(1_000_000);

    record Usage(long input, long output, long reasoning, long cacheRead, long cacheWrite) {
        static final Usage ZERO = new Usage(0, 0, 0, 0, 0);
    }

    record MediaSpec(int count, int durationSec, String size, String resolution, String quality, Boolean audio) {
        static MediaSpec forImage(int count, String size, String quality) {
            return new MediaSpec(Math.max(1, count), 0, size, null, quality, null);
        }

        static MediaSpec forVideo(int durationSec, String resolution, Boolean audio) {
            return new MediaSpec(1, Math.max(1, durationSec), null, resolution, null, audio);
        }
    }

    record MediaJobCost(BigInteger billedNanoUsd, BigInteger upstreamCostNanoUsd) {}

    record Media(BigInteger unitPrice, Map<String, BigDecimal> multipliers) {
        static Media from(JsonObject config) {
            if (config == null) return new Media(BigInteger.ZERO, Map.of());
            var rates = new HashMap<String, BigDecimal>();
            for (Object value : config.getJsonArray("specMultipliers", new JsonArray())) {
                var item = (JsonObject) value;
                rates.put(item.getString("specCode"), new BigDecimal(item.getString("multiplier")));
            }
            String rawUnit = config.getString("unitPriceNanoUsd");
            BigInteger unit = rawUnit == null || rawUnit.isBlank() ? BigInteger.ZERO : new BigInteger(rawUnit);
            return new Media(unit, Map.copyOf(rates));
        }

        BigInteger amount(long count, String size, String quality) {
            BigDecimal rate = firstRate(
                    size != null && quality != null ? size + ":" + quality : null,
                    size, quality, "default");
            return new BigDecimal(unitPrice.multiply(BigInteger.valueOf(count))).multiply(rate).toBigInteger();
        }

        BigInteger amount(String mode, MediaSpec spec) {
            if (spec == null) return amount(1, null, null);
            return switch (mode) {
                case "PER_IMAGE" -> amount(Math.max(1, spec.count()), spec.size(), spec.quality());
                case "PER_VIDEO_SECOND" -> {
                    BigDecimal rate = videoRate(spec.resolution(), spec.audio());
                    long seconds = Math.max(1, spec.durationSec());
                    yield new BigDecimal(unitPrice.multiply(BigInteger.valueOf(seconds))).multiply(rate).toBigInteger();
                }
                case "PER_JOB" -> {
                    BigDecimal rate = firstRate(
                            spec.size() != null && spec.quality() != null ? spec.size() + ":" + spec.quality() : null,
                            spec.resolution() != null && spec.audio() != null
                                    ? spec.resolution() + ":" + (spec.audio() ? "audio" : "no-audio") : null,
                            spec.resolution() != null && spec.audio() != null
                                    ? spec.resolution() + ":" + spec.audio() : null,
                            spec.size(), spec.resolution(), spec.quality(),
                            spec.audio() != null ? (spec.audio() ? "audio" : "no-audio") : null,
                            spec.audio() != null ? String.valueOf(spec.audio()) : null,
                            "default");
                    yield new BigDecimal(unitPrice).multiply(rate).toBigInteger();
                }
                default -> BigInteger.ZERO;
            };
        }

        private BigDecimal videoRate(String resolution, Boolean audio) {
            String resAudio = resolution != null && audio != null ? resolution + ":" + (audio ? "audio" : "no-audio") : null;
            String resSilent = resolution != null && audio != null ? resolution + ":" + (audio ? "audio" : "silent") : null;
            String resBool = resolution != null && audio != null ? resolution + ":" + audio : null;
            String audioKey = audio != null ? (audio ? "audio" : "no-audio") : null;
            String silentKey = audio != null ? (audio ? "audio" : "silent") : null;
            String boolKey = audio != null ? String.valueOf(audio) : null;
            return firstRate(resAudio, resSilent, resBool, resolution, audioKey, silentKey, boolKey, "default");
        }

        private BigDecimal firstRate(String... candidates) {
            for (String candidate : candidates) {
                if (candidate == null) continue;
                BigDecimal rate = multipliers.get(candidate);
                if (rate != null) return rate;
            }
            return BigDecimal.ONE;
        }
    }

    record TieredPricing(long longContextThresholdTokens, BigInteger input, BigInteger output, BigInteger reasoning,
                         BigInteger cacheRead, BigInteger cacheWrite) {
        static TieredPricing from(JsonObject config) {
            if (config == null) return null;
            String reasoning = config.getString("reasoningPriceNanoUsd");
            return new TieredPricing(config.getLong("longContextThresholdTokens"),
                    new BigInteger(config.getString("inputPriceNanoUsd")),
                    new BigInteger(config.getString("outputPriceNanoUsd")),
                    reasoning == null ? null : new BigInteger(reasoning),
                    new BigInteger(config.getString("cacheReadPriceNanoUsd")),
                    new BigInteger(config.getString("cacheWritePriceNanoUsd")));
        }

        boolean applies(Usage usage) {
            return BigInteger.valueOf(usage.input()).add(BigInteger.valueOf(usage.cacheRead()))
                    .add(BigInteger.valueOf(usage.cacheWrite())).compareTo(BigInteger.valueOf(longContextThresholdTokens)) > 0;
        }
    }

    record Price(String mode, BigInteger input, BigInteger output, BigInteger reasoning,
                 BigInteger cacheRead, BigInteger cacheWrite, Media media, TieredPricing tieredPricing) {
        Price override(JsonObject config) {
            if (config == null || config.isEmpty()) return this;
            JsonObject mediaConfig = config.getJsonObject("pricingConfigJson");
            if (mediaConfig == null && config.containsKey("unitPriceNanoUsd")) {
                mediaConfig = config;
            }
            var tier = TieredPricing.from(config.getJsonObject("tieredPricing"));
            return new Price(mode, amount(config, "input", input), amount(config, "output", output),
                    amount(config, "reasoning", reasoning), amount(config, "cacheRead", cacheRead),
                    amount(config, "cacheWrite", cacheWrite), mediaConfig == null ? media : Media.from(mediaConfig),
                    tier == null ? tieredPricing : tier);
        }

        private static BigInteger amount(JsonObject config, String dimension, BigInteger fallback) {
            String value = config.getString(dimension + "PriceNanoUsdPerMillionTokens");
            return value == null ? fallback : new BigInteger(value);
        }

        BigInteger calculate(Usage usage, long images, String size, String quality) {
            return calculate(usage, images, size, quality, 0L, 0L);
        }

        BigInteger calculate(Usage usage, long images, String size, String quality, long audioDurationMs, long inputCharCount) {
            if ("PER_IMAGE".equals(mode)) return media.amount(images, size, quality);
            if ("PER_JOB".equals(mode)) return media.amount(1, size, quality);
            if ("PER_AUDIO_SECOND".equals(mode)) {
                if (audioDurationMs <= 0L) return BigInteger.ZERO;
                return BigInteger.valueOf(audioDurationMs).multiply(media.unitPrice()).divide(BigInteger.valueOf(1000));
            }
            if ("PER_1K_CHARS".equals(mode)) {
                if (inputCharCount <= 0L) return BigInteger.ZERO;
                return BigInteger.valueOf(inputCharCount).multiply(media.unitPrice()).divide(BigInteger.valueOf(1000));
            }
            if (!"TOKEN".equals(mode)) return BigInteger.ZERO;
            if (tieredPricing != null && tieredPricing.applies(usage)) {
                return tokenAmount(usage, tieredPricing.input(), tieredPricing.output(), tieredPricing.reasoning(),
                        tieredPricing.cacheRead(), tieredPricing.cacheWrite());
            }
            return tokenAmount(usage, input, output, reasoning, cacheRead, cacheWrite);
        }

        private static BigInteger tokenAmount(Usage usage, BigInteger input, BigInteger output, BigInteger reasoning,
                                              BigInteger cacheRead, BigInteger cacheWrite) {
            return component(usage.input(), input).add(component(usage.output(), output))
                    .add(component(usage.reasoning(), reasoning == null ? output : reasoning))
                    .add(component(usage.cacheRead(), cacheRead)).add(component(usage.cacheWrite(), cacheWrite))
                    .divide(MILLION);
        }

        BigInteger mediaAmount(MediaSpec spec) {
            return media.amount(mode, spec);
        }

        private static BigInteger component(long tokens, BigInteger price) {
            return BigInteger.valueOf(tokens).multiply(price);
        }
    }

    static BigInteger estimateMediaJobCost(GwConfigSnapshot.Route route, GwConfigSnapshot.Target target, MediaSpec spec) {
        if (route == null) return BigInteger.ZERO;
        return route.price().mediaAmount(spec);
    }

    static MediaJobCost calculateActualMediaJobCost(GwConfigSnapshot.Route route, GwConfigSnapshot.Target target,
                                                    int actualCount, int actualDurationSec, MediaSpec spec) {
        MediaSpec base = spec == null ? new MediaSpec(1, 1, null, null, null, null) : spec;
        int count = actualCount > 0 ? actualCount : Math.max(1, base.count());
        int duration = actualDurationSec > 0 ? actualDurationSec : Math.max(1, base.durationSec());
        MediaSpec actual = new MediaSpec(count, duration, base.size(), base.resolution(), base.quality(), base.audio());
        BigInteger billed = route == null ? BigInteger.ZERO : route.price().mediaAmount(actual);
        BigInteger upstream = target == null ? BigInteger.ZERO : target.upstreamPrice().mediaAmount(actual);
        return new MediaJobCost(billed, upstream);
    }

    static Price routePrice(String mode, long input, long output, Long reasoning, long cacheRead, long cacheWrite,
                            JsonObject config) {
        return new Price(mode, BigInteger.valueOf(input), BigInteger.valueOf(output),
                reasoning == null ? null : BigInteger.valueOf(reasoning), BigInteger.valueOf(cacheRead),
                BigInteger.valueOf(cacheWrite), Media.from(config),
                config == null ? null : TieredPricing.from(config.getJsonObject("tieredPricing")));
    }
}
