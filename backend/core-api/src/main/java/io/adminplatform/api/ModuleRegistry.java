package io.adminplatform.api;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public final class ModuleRegistry {
    public static final String CORE_VERSION = "1.8.0";

    private final List<ModuleInfo> modules;
    private final Set<String> enabledKeys;

    public ModuleRegistry(List<AdminExtension> extensions, Set<String> enabledFlags) {
        var discovered = new ArrayList<ModuleInfo>();
        discovered.add(new ModuleInfo("core", "Admin Platform Core", CORE_VERSION, "Core administration platform",
                true, true, null, List.of()));
        var keys = new HashSet<String>();
        keys.add("core");
        for (AdminExtension extension : extensions) {
            ModuleDescriptor descriptor = extension.descriptor();
            if (!keys.add(descriptor.key()))
                throw new IllegalStateException("Duplicate module key: " + descriptor.key());
            String flag = extension.enableFlag();
            discovered.add(new ModuleInfo(descriptor.key(), descriptor.name(), descriptor.version(),
                    descriptor.description(), flag == null || enabledFlags.contains(flag), false, flag,
                    descriptor.dependencies()));
        }
        modules = List.copyOf(discovered);
        enabledKeys = modules.stream().filter(ModuleInfo::enabled).map(ModuleInfo::key)
                .collect(Collectors.toUnmodifiableSet());
        for (ModuleInfo module : modules) {
            if (!module.enabled()) continue;
            for (String dependency : module.dependencies()) {
                if (!isEnabled(dependency))
                    throw new IllegalStateException("Module '" + module.key() + "' requires enabled module '" + dependency + "'");
            }
        }
    }

    public Set<String> enabledKeys() { return enabledKeys; }
    public boolean isEnabled(String key) { return enabledKeys.contains(key); }
    public List<ModuleInfo> modules() { return modules; }
}
