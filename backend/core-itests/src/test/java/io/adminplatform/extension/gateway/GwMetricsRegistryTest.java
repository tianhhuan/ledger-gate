package io.adminplatform.extension.gateway;

import java.util.HashSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol.OPENAI;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.RouteType.CHAT;
import static org.junit.jupiter.api.Assertions.*;

final class GwMetricsRegistryTest {
    @Test void rendersCountersGaugesAndCumulativeHistograms() {
        var registry = new GwMetricsRegistry();
        registry.recordRequest(CHAT, OPENAI, 200, 50_000_000);
        registry.recordRequest(CHAT, OPENAI, 429, 150_000_000);
        registry.recordRequest(CHAT, OPENAI, 499, 61_000_000_000L);
        registry.recordRejection("KEY_CONCURRENCY_LIMIT");
        registry.concurrencyInflight.increment();
        registry.recordTtft(100);
        registry.recordTtft(350);
        String text = registry.render(new GwMetricsRegistry.Gauges(2, 3, 42, 1234, 5, 6, -1, 0, 7));

        assertTrue(text.contains("eladmin_gw_requests_total{route_type=\"chat\",protocol=\"openai\",status_class=\"499\"} 1\n"));
        assertTrue(text.contains("eladmin_gw_policy_rejections_total{reason=\"concurrency_key\"} 1\n"));
        assertTrue(text.contains("eladmin_gw_concurrency_inflight 1\n"));
        assertTrue(text.contains("eladmin_gw_snapshot_epoch 42\n"));
        assertTrue(text.contains("eladmin_gw_ingestion_queue_size{queue=\"redis\"} 6\n"));
        assertTrue(text.contains("eladmin_gw_reconcile_last_status -1\n"));
        assertHistogramSample(text, "request_duration_seconds", "{le=\"0.05\"}", 1);
        assertHistogramSample(text, "request_duration_seconds", "{le=\"0.1\"}", 1);
        assertHistogramSample(text, "request_duration_seconds", "{le=\"0.25\"}", 2);
        assertHistogramSample(text, "request_duration_seconds", "{le=\"+Inf\"}", 3);
        assertHistogramSample(text, "ttft_seconds", "{le=\"0.1\"}", 1);
        assertHistogramSample(text, "ttft_seconds", "{le=\"0.5\"}", 2);
        assertHistogramSample(text, "ttft_seconds", "{le=\"+Inf\"}", 2);
        assertTrue(text.contains("eladmin_gw_request_duration_seconds_sum 61.2\n"));
        assertTrue(text.contains("eladmin_gw_request_duration_seconds_count 3\n"));
        assertTrue(text.contains("eladmin_gw_ttft_seconds_sum 0.45\n"));
        assertTrue(text.contains("eladmin_gw_ttft_seconds_count 2\n"));

        var samplePattern = Pattern.compile("([a-z_][a-z_0-9]*(?:\\{[a-z_]+=\"[+a-zA-Z0-9._-]+\"(?:,[a-z_]+=\"[+a-zA-Z0-9._-]+\")*\\})?) (-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)");
        var families = new HashSet<String>();
        var samples = new HashSet<String>();
        for (String line : text.lines().toList()) {
            if (line.startsWith("# TYPE ")) {
                var parts = line.split(" ");
                assertTrue(families.add(parts[2]), line);
                assertTrue(text.contains("# HELP " + parts[2] + " "), line);
                assertTrue(parts[3].matches("counter|gauge|histogram"), line);
            } else if (!line.startsWith("# HELP ")) {
                var sample = samplePattern.matcher(line);
                assertTrue(sample.matches(), line);
                assertTrue(samples.add(sample.group(1)), line);
            }
        }
        assertEquals(14, families.size());
        assertTrue(text.contains("eladmin_gw_upstream_key_models_cooling 7\n"));
        assertTrue(text.endsWith("\n"));
    }

    @Test void escapesPrometheusLabelSpecialCharacters() {
        assertEquals("a\\\\b\\\"c\\nd", GwMetricsRegistry.escapeLabel("a\\b\"c\nd"));
    }

    private static void assertHistogramSample(String text, String metric, String bucketLabel, long count) {
        assertTrue(text.contains("eladmin_gw_" + metric + "_bucket" + bucketLabel + " " + count + "\n"));
    }
}
