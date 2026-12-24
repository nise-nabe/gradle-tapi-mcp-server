package com.example.gradle.mcp.resolution;

import java.io.Serializable;

public interface McpResolvedComponentIdentity extends Serializable {
    String getDisplayName();

    String getGroup();

    String getModule();

    String getVersion();

    /**
     * Unique project path within a composite build tree when the component is a project.
     * Null for module/unknown components and on Gradle versions that do not expose it.
     */
    default String getBuildTreePath() {
        return null;
    }
}
