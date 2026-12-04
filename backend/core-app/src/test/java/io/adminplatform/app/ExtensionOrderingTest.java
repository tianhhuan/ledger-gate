package io.adminplatform.app;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.security.AdminRealmAuthenticator;
import io.vertx.core.Future;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ExtensionOrderingTest {
    @Test
    void filtersDisabledExtensionsSortsByOrderThenClassNameAndStopsInReverseOrder() throws Exception {
        var trace = new ArrayList<String>();

        AdminExtension late = new LateExtension(trace);
        AdminExtension tieB = new BetaExtension(trace);
        AdminExtension tieA = new AlphaExtension(trace);
        AdminExtension early = new EarlyExtension(trace);
        AdminExtension disabled = new DisabledExtension(trace);

        List<AdminExtension> resolved = Main.resolveExtensions(
                Set.of("ENABLED_FLAG"),
                List.of(late, tieB, disabled, tieA, early));

        assertEquals(List.of(early, tieA, tieB, late), resolved);

        resolved.forEach(ext -> ext.initialize(null));
        assertEquals(List.of("init:early", "init:alpha", "init:beta", "init:late"), trace);

        trace.clear();
        Main.stopExtensions(resolved).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(List.of("stop:late", "stop:beta", "stop:alpha", "stop:early"), trace);
    }

    @Test
    void adminRealmAuthenticatorUsesBearerAuthScheme() {
        assertEquals("bearerAuth", AdminRealmAuthenticator.SCHEME);
        assertThrows(NullPointerException.class, () -> new AdminRealmAuthenticator(null));
    }

    private abstract static class RecordingExtension implements AdminExtension {
        private final List<String> trace;
        private final String name;
        private final int order;
        private final String flag;

        RecordingExtension(List<String> trace, String name, int order, String flag) {
            this.trace = trace;
            this.name = name;
            this.order = order;
            this.flag = flag;
        }

        @Override public int order() { return order; }
        @Override public String enableFlag() { return flag; }
        @Override public void initialize(io.adminplatform.api.ExtensionContext context) { trace.add("init:" + name); }
        @Override public Future<Void> stop() {
            trace.add("stop:" + name);
            return Future.succeededFuture();
        }
    }

    private static final class EarlyExtension extends RecordingExtension {
        EarlyExtension(List<String> trace) { super(trace, "early", -10, null); }
    }

    private static final class AlphaExtension extends RecordingExtension {
        AlphaExtension(List<String> trace) { super(trace, "alpha", 0, "ENABLED_FLAG"); }
    }

    private static final class BetaExtension extends RecordingExtension {
        BetaExtension(List<String> trace) { super(trace, "beta", 0, null); }
    }

    private static final class LateExtension extends RecordingExtension {
        LateExtension(List<String> trace) { super(trace, "late", 50, null); }
    }

    private static final class DisabledExtension extends RecordingExtension {
        DisabledExtension(List<String> trace) { super(trace, "disabled", -100, "MISSING_FLAG"); }
    }
}
