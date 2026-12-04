package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ModuleDescriptor;
import io.adminplatform.api.ModuleInfo;
import io.adminplatform.api.ModuleRegistry;
import io.adminplatform.extension.gateway.AiGatewayExtension;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ModuleRegistryTest {
    private final AdminExtension ledger = new LedgerAdminExtension();
    private final AdminExtension gateway = new AiGatewayExtension();

    @Test void alwaysRegistersCoreAndKeepsDisabledModules() {
        var registry = new ModuleRegistry(List.of(gateway, ledger), Set.of());
        assertEquals(new ModuleInfo("core", "Admin Platform Core", ModuleRegistry.CORE_VERSION, "Core administration platform",
                true, true, null, List.of()), registry.modules().getFirst());
        assertEquals(List.of("core", "ai-gateway", "ledger"), registry.modules().stream().map(ModuleInfo::key).toList());
        assertEquals(Set.of("core"), registry.enabledKeys());
        assertFalse(registry.isEnabled("ai-gateway"));
    }

    @Test void rejectsDuplicateKeysEvenWhenDisabledAndReservesCore() {
        assertTrue(assertThrows(IllegalStateException.class, () ->
                new ModuleRegistry(List.of(ledger, new LedgerAdminExtension()), Set.of())).getMessage().contains("ledger"));
        var conflicting = new AdminExtension() {
            @Override public ModuleDescriptor descriptor() {
                return new ModuleDescriptor("core", "Conflict", "1.0.0", "", List.of());
            }
        };
        assertTrue(assertThrows(IllegalStateException.class, () ->
                new ModuleRegistry(List.of(conflicting), Set.of())).getMessage().contains("core"));
    }

    @Test void requiresDependenciesToBeEnabled() {
        var failure = assertThrows(IllegalStateException.class, () ->
                new ModuleRegistry(List.of(gateway, ledger), Set.of(gateway.enableFlag())));
        assertEquals("Module 'ai-gateway' requires enabled module 'ledger'", failure.getMessage());
    }

    @Test void enablesValidCombinationRegardlessOfDiscoveryOrder() {
        var registry = new ModuleRegistry(List.of(gateway, ledger), Set.of(ledger.enableFlag(), gateway.enableFlag()));
        assertEquals(Set.of("core", "ledger", "ai-gateway"), registry.enabledKeys());
        assertTrue(registry.isEnabled("ledger"));
        assertFalse(registry.isEnabled("unknown"));
    }

    @Test void validatesDescriptorKeyAndCopiesDependencies() {
        for (String key : new String[] { null, "", "Ledger", "1ledger", "ai_gateway" })
            assertThrows(IllegalArgumentException.class, () -> new ModuleDescriptor(key, "", "", "", List.of()));
        var dependencies = new ArrayList<>(List.of("core"));
        var descriptor = new ModuleDescriptor("example", "Example", "1.0.0", "", dependencies);
        dependencies.clear();
        assertEquals(List.of("core"), descriptor.dependencies());
    }
}
