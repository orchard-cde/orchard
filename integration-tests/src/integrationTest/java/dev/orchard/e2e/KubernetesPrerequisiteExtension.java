package dev.orchard.e2e;

import dev.orchard.vine.KubernetesClients;
import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.apis.CoreV1Api;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Skips the Kubernetes E2E test when the cluster {@code scripts/setup-kind-e2e.sh} prepares, or an
 * OpenSSH client, is not available. With {@code -Dorchard.e2e.require-kubernetes=true} a missing
 * prerequisite fails the class instead. Only the kubeconfig that script writes is read, never the
 * environment's, so the test cannot plant on a cluster it was not pointed at.
 */
public class KubernetesPrerequisiteExtension implements ExecutionCondition {

    static final String REQUIRE_KUBERNETES_PROPERTY = "orchard.e2e.require-kubernetes";
    static final String OUTPUT_PREFIX = "[kubernetes-prerequisites] ";
    static final String NAMESPACE = "orchard-groves";
    static final String HOST_IMAGE = "localhost/orchard-grove-host:e2e";

    static Path kubeconfig() {
        return Path.of(System.getProperty("orchard.e2e.kubeconfig",
            System.getProperty("user.home") + "/.kube/orchard-e2e.config"));
    }

    static Path gatewayJar() {
        return Path.of(System.getProperty("orchard.e2e.gateway-jar", "../gateway/build/libs/gateway-0.1.0-SNAPSHOT.jar"));
    }

    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        List<String> missing = new ArrayList<>();
        for (String tool : List.of("ssh", "ssh-keygen")) {
            if (Arrays.stream(System.getenv("PATH").split(File.pathSeparator))
                .noneMatch(dir -> new File(dir, tool).canExecute())) {
                missing.add(tool + " not found on PATH");
            }
        }
        if (!Files.isRegularFile(gatewayJar())) {
            missing.add("Gateway jar not found at " + gatewayJar() + " (./gradlew :gateway:bootJar)");
        }
        if (!Files.isRegularFile(kubeconfig())) {
            missing.add("No kubeconfig at " + kubeconfig() + " (run scripts/setup-kind-e2e.sh)");
        } else {
            checkCluster(missing);
        }

        if (missing.isEmpty()) {
            return ConditionEvaluationResult.enabled("All Kubernetes prerequisites are available");
        }

        boolean required = Boolean.getBoolean(REQUIRE_KUBERNETES_PROPERTY);
        String reason = "Kubernetes prerequisites missing — " + (required ? "failing " : "skipping ")
            + context.getRequiredTestClass().getSimpleName() + ":\n  - " + String.join("\n  - ", missing);
        reason.lines().forEach(line -> System.err.println(OUTPUT_PREFIX + line));
        if (required) {
            throw new IllegalStateException(reason + "\n(" + REQUIRE_KUBERNETES_PROPERTY + "=true)");
        }
        return ConditionEvaluationResult.disabled(reason);
    }

    private static void checkCluster(List<String> missing) {
        ApiClient client = KubernetesClients.create(kubeconfig());
        try {
            CoreV1Api api = new CoreV1Api(client);
            try {
                api.readNamespace(NAMESPACE).execute();
            } catch (ApiException e) {
                if (e.getCode() != 404) {
                    throw e;
                }
                missing.add("Namespace " + NAMESPACE + " not found (run scripts/setup-kind-e2e.sh)");
            }
            boolean loaded = api.listNode().execute().getItems().stream()
                .flatMap(node -> node.getStatus().getImages().stream())
                .anyMatch(image -> image.getNames().contains(HOST_IMAGE));
            if (!loaded) {
                missing.add("Image " + HOST_IMAGE + " is on no node (run scripts/setup-kind-e2e.sh)");
            }
        } catch (ApiException | RuntimeException e) {
            missing.add("Cluster not reachable: " + e.getMessage());
        } finally {
            KubernetesClients.close(client);
        }
    }
}
