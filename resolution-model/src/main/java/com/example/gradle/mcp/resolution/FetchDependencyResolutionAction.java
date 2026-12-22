package com.example.gradle.mcp.resolution;

import org.gradle.tooling.BuildAction;
import org.gradle.tooling.BuildController;
import org.gradle.tooling.model.gradle.BasicGradleProject;
import org.gradle.tooling.model.gradle.GradleBuild;

import java.io.Serializable;

/**
 * Fetches {@link McpDependencyResolution} with parameters. The model builder is registered
 * by {@link McpDependencyResolutionPlugin} via an MCP-owned init script.
 *
 * <p>When {@code configuration} is null or blank, the action returns a configuration catalog
 * instead of a {@code ResolutionResult} graph.
 */
public final class FetchDependencyResolutionAction
        implements BuildAction<McpDependencyResolution>, Serializable {
    private static final long serialVersionUID = 2L;

    private final String projectPath;
    private final String configuration;
    private final String dependency;
    private final int maxDependencies;
    private final int maxComponents;
    private final boolean includeAttributes;
    private final boolean includeOutgoingVariants;
    private final int maxConfigurations;

    public FetchDependencyResolutionAction(
            String projectPath,
            String configuration,
            String dependency,
            int maxDependencies,
            int maxComponents
    ) {
        this(projectPath, configuration, dependency, maxDependencies, maxComponents, false, false, 0);
    }

    public FetchDependencyResolutionAction(
            String projectPath,
            String configuration,
            String dependency,
            int maxDependencies,
            int maxComponents,
            boolean includeAttributes,
            boolean includeOutgoingVariants,
            int maxConfigurations
    ) {
        this.projectPath = projectPath;
        this.configuration = configuration;
        this.dependency = dependency;
        this.maxDependencies = maxDependencies;
        this.maxComponents = maxComponents;
        this.includeAttributes = includeAttributes;
        this.includeOutgoingVariants = includeOutgoingVariants;
        this.maxConfigurations = maxConfigurations;
    }

    @Override
    public McpDependencyResolution execute(BuildController controller) {
        String targetPath = trimToNull(projectPath);
        if (targetPath == null) {
            targetPath = ":";
        }
        String requestedPath = targetPath;
        if (!targetPath.startsWith(":")) {
            targetPath = ":" + targetPath;
        }
        BasicGradleProject target = findProjectByPath(controller.getBuildModel(), targetPath);
        if (target == null) {
            throw new IllegalArgumentException("Unknown projectPath: " + requestedPath);
        }
        return controller.getModel(
                target,
                McpDependencyResolution.class,
                McpDependencyResolutionParams.class,
                this::configureParams
        );
    }

    private void configureParams(McpDependencyResolutionParams params) {
        params.setProjectPath(projectPath);
        params.setConfiguration(configuration);
        params.setDependency(dependency);
        params.setMaxDependencies(maxDependencies);
        params.setMaxComponents(maxComponents);
        params.setIncludeAttributes(includeAttributes);
        params.setIncludeOutgoingVariants(includeOutgoingVariants);
        params.setMaxConfigurations(maxConfigurations);
    }

    private static BasicGradleProject findProjectByPath(GradleBuild build, String projectPath) {
        for (BasicGradleProject project : build.getProjects()) {
            if (projectPath.equals(project.getPath())) {
                return project;
            }
        }
        return null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
