package io.adminplatform.api;

import java.util.List;
import java.util.Objects;

public record ModuleDescriptor(String key, String name, String version, String description, List<String> dependencies) {
    public ModuleDescriptor {
        if (key == null || key.length() > 64 || !key.matches("^[a-z][a-z0-9-]*$"))
            throw new IllegalArgumentException("Invalid module key: " + key);
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(version, "version");
        Objects.requireNonNull(description, "description");
        dependencies = List.copyOf(dependencies);
    }
}
