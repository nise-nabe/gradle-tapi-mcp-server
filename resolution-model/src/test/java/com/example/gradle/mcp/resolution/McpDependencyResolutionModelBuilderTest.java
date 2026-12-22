package com.example.gradle.mcp.resolution;

import org.gradle.api.artifacts.ConfigurationContainer;
import org.gradle.api.internal.project.ProjectInternal;
import org.gradle.api.internal.project.ProjectState;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;

class McpDependencyResolutionModelBuilderTest {
    @Test
    void catalogReadsRunInsideTargetProjectLock() {
        AtomicInteger lockAcquisitions = new AtomicInteger();
        ProjectInternal child = project(":sub-a", projectState(lockAcquisitions));

        Object model = new McpDependencyResolutionModelBuilder().buildAll(
                McpDependencyResolution.class.getName(),
                parameters(":sub-a", null),
                child
        );

        assertEquals(1, lockAcquisitions.get());
        assertEquals(":sub-a", ((McpDependencyResolution) model).getProjectPath());
    }

    private static ProjectInternal project(String path, ProjectState owner) {
        InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "getOwner" -> owner;
            case "getPath" -> path;
            case "getConfigurations" -> configurationContainer();
            case "toString" -> "project " + path;
            default -> defaultValue(method.getReturnType());
        };
        return (ProjectInternal) Proxy.newProxyInstance(
                ProjectInternal.class.getClassLoader(),
                new Class<?>[]{ProjectInternal.class},
                handler
        );
    }

    private static ProjectState projectState(AtomicInteger lockAcquisitions) {
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getName().equals("fromMutableState")) {
                lockAcquisitions.incrementAndGet();
                @SuppressWarnings("unchecked")
                Function<ProjectInternal, Object> function = (Function<ProjectInternal, Object>) args[0];
                return function.apply(null);
            }
            return defaultValue(method.getReturnType());
        };
        return (ProjectState) Proxy.newProxyInstance(
                ProjectState.class.getClassLoader(),
                new Class<?>[]{ProjectState.class},
                handler
        );
    }

    private static ConfigurationContainer configurationContainer() {
        return (ConfigurationContainer) Proxy.newProxyInstance(
                ConfigurationContainer.class.getClassLoader(),
                new Class<?>[]{ConfigurationContainer.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("iterator")) {
                        return List.of().iterator();
                    }
                    return defaultValue(method.getReturnType());
                }
        );
    }


    private static McpDependencyResolutionParams parameters(String projectPath, String configuration) {
        return (McpDependencyResolutionParams) Proxy.newProxyInstance(
                McpDependencyResolutionParams.class.getClassLoader(),
                new Class<?>[]{McpDependencyResolutionParams.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getProjectPath" -> projectPath;
                    case "getConfiguration" -> configuration;
                    case "toString" -> "parameters";
                    default -> defaultValue(method.getReturnType());
                }
        );
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0.0;
        }
        if (type == float.class) {
            return 0.0f;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == char.class) {
            return '\0';
        }
        return null;
    }
}
