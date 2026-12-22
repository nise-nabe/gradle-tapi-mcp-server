package com.example.gradle.mcp.resolution;

import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.result.ResolutionResult;
import org.gradle.api.internal.project.ProjectInternal;
import org.gradle.tooling.provider.model.ParameterizedToolingModelBuilder;
import org.gradle.util.GradleVersion;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

final class McpDependencyResolutionModelBuilder
        implements ParameterizedToolingModelBuilder<McpDependencyResolutionParams> {

    @Override
    public boolean canBuild(String modelName) {
        return McpDependencyResolution.class.getName().equals(modelName);
    }

    @Override
    public Class<McpDependencyResolutionParams> getParameterType() {
        return McpDependencyResolutionParams.class;
    }

    @Override
    public Object buildAll(String modelName, Project project) {
        throw new IllegalArgumentException(
                "McpDependencyResolution requires parameters. " +
                        "Use a parameterized tooling model request; omit configuration to list names."
        );
    }

    @Override
    public Object buildAll(String modelName, McpDependencyResolutionParams parameter, Project project) {
        Objects.requireNonNull(parameter, "parameter");
        Project target = resolveProject(project, parameter.getProjectPath());
        String configurationName = trimToNull(parameter.getConfiguration());
        if (configurationName == null) {
            return catalog(
                    target,
                    parameter.getIncludeAttributes(),
                    parameter.getIncludeOutgoingVariants(),
                    parameter.getMaxConfigurations()
            );
        }
        Configuration configuration = findResolvableConfiguration(target, configurationName);
        return withProjectLock(target, () -> {
            ResolutionResult resolutionResult = configuration.getIncoming().getResolutionResult();
            return ResolutionResultMapper.map(
                    target.getPath(),
                    configuration.getName(),
                    parameter.getDependency(),
                    resolutionResult,
                    parameter.getMaxDependencies(),
                    parameter.getMaxComponents()
            );
        });
    }

    static DefaultMcpDependencyResolution catalog(
            Project project,
            boolean includeAttributes,
            boolean includeOutgoingVariants,
            int maxConfigurations
    ) {
        List<McpConfigurationSummary> all = new ArrayList<>();
        for (Configuration configuration : project.getConfigurations()) {
            all.add(ConfigurationSnapshots.from(configuration, includeAttributes, includeOutgoingVariants));
        }
        List<McpConfigurationSummary> selected = ConfigurationCatalogMapper.selectResolvableOrConsumable(all);
        ConfigurationCatalogMapper.CatalogSlice slice =
                ConfigurationCatalogMapper.cap(selected, maxConfigurations);
        return DefaultMcpDependencyResolution.catalog(
                project.getPath(),
                slice.configurations,
                slice.truncated,
                slice.totalCount
        );
    }

    private static <T> T withProjectLock(Project target, Supplier<T> action) {
        // Gradle 9 requires the owning project's exclusive lock when a model resolves a
        // configuration outside task execution. Older releases do not enforce that lock,
        // and some do not expose ProjectInternal.getOwner().
        if (requiresProjectLock(target) && target instanceof ProjectInternal projectInternal) {
            return projectInternal.getOwner().fromMutableState(project -> action.get());
        }
        return action.get();
    }

    private static boolean requiresProjectLock(Project target) {
        try {
            GradleVersion version = GradleVersion.version(target.getGradle().getGradleVersion()).getBaseVersion();
            return version.compareTo(GradleVersion.version("9.0")) >= 0;
        } catch (RuntimeException exception) {
            return true;
        }
    }

    private static Project resolveProject(Project project, String projectPath) {
        if (projectPath == null || projectPath.isBlank() || ":".equals(projectPath.trim())) {
            return project.getRootProject();
        }
        String path = projectPath.trim();
        Project found = project.getRootProject().findProject(path);
        if (found == null) {
            throw new IllegalArgumentException("Unknown projectPath: " + path);
        }
        return found;
    }

    private static Configuration findResolvableConfiguration(Project project, String configurationName) {
        Configuration configuration = project.getConfigurations().findByName(configurationName);
        if (configuration == null) {
            throw new IllegalArgumentException(
                    "Unknown configuration '" + configurationName + "' on project " + project.getPath() +
                            ". Omit configuration to list names. " + resolvableSuffix(project)
            );
        }
        if (!configuration.isCanBeResolved()) {
            throw new IllegalArgumentException(
                    "Configuration '" + configurationName + "' on " + project.getPath() +
                            " is not resolvable (canBeResolved=false). " +
                            "Omit configuration to list names. " + resolvableSuffix(project)
            );
        }
        return configuration;
    }

    private static String resolvableSuffix(Project project) {
        List<String> names = new ArrayList<>();
        for (Configuration configuration : project.getConfigurations()) {
            if (configuration.isCanBeResolved()) {
                names.add(configuration.getName());
            }
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return ConfigurationCatalogMapper.resolvableSuffix(names);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
