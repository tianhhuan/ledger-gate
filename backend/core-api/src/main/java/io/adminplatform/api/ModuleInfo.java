package io.adminplatform.api;

import java.util.List;

public record ModuleInfo(String key, String name, String version, String description, boolean enabled,
                         boolean builtin, String enableFlag, List<String> dependencies) {
    public ModuleInfo {
        dependencies = List.copyOf(dependencies);
    }
}
