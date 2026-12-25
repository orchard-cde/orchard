package dev.orchard.e2e;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.testcontainers.DockerClientFactory;

/**
 * Skips tests that only need a container engine for Testcontainers. Unlike
 * {@link ContainerPrerequisiteExtension} it needs no application context and no devcontainer CLI.
 * With {@code -Dorchard.e2e.require-container=true} a missing engine fails the class instead.
 */
public class DockerEnginePrerequisiteExtension implements ExecutionCondition {

    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        if (DockerClientFactory.instance().isDockerAvailable()) {
            return ConditionEvaluationResult.enabled("A container engine is available");
        }

        boolean required = Boolean.getBoolean(ContainerPrerequisiteExtension.REQUIRE_CONTAINER_PROPERTY);
        String reason = "Container prerequisites missing — " + (required ? "failing " : "skipping ")
            + context.getRequiredTestClass().getSimpleName() + ": no container engine reachable by Testcontainers";
        System.err.println(ContainerPrerequisiteExtension.OUTPUT_PREFIX + reason);
        if (required) {
            throw new IllegalStateException(
                reason + "\n(" + ContainerPrerequisiteExtension.REQUIRE_CONTAINER_PROPERTY + "=true)");
        }
        return ConditionEvaluationResult.disabled(reason);
    }
}
