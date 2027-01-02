package org.orchard.e2e;

import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.apis.CoreV1Api;
import io.kubernetes.client.openapi.models.V1Container;
import io.kubernetes.client.openapi.models.V1Namespace;
import io.kubernetes.client.openapi.models.V1ObjectMeta;
import io.kubernetes.client.openapi.models.V1Pod;
import io.kubernetes.client.openapi.models.V1PodSpec;
import io.kubernetes.client.openapi.models.V1Service;
import io.kubernetes.client.openapi.models.V1ServicePort;
import io.kubernetes.client.openapi.models.V1ServiceSpec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A real Woodshed in the kind cluster, in a namespace of its own, with an access log. */
final class WoodshedPod implements AutoCloseable {

    private static final String NAMESPACE = "orchard-e2e-woodshed";
    private static final String NAME = "woodshed";

    static final String URL = "http://woodshed." + NAMESPACE + ".svc.cluster.local:5050";

    private final CoreV1Api api;

    private WoodshedPod(CoreV1Api api) {
        this.api = api;
    }

    static WoodshedPod start(CoreV1Api api) throws Exception {
        WoodshedPod woodshed = new WoodshedPod(api);
        woodshed.delete();
        api.createNamespace(new V1Namespace().metadata(new V1ObjectMeta().name(NAMESPACE))).execute();
        // No readiness probe: a frozen pod must stay behind its Service, so that connections reach it.
        api.createNamespacedPod(NAMESPACE, new V1Pod()
            .metadata(new V1ObjectMeta().name(NAME).labels(Map.of("app", NAME)))
            .spec(new V1PodSpec().addContainersItem(new V1Container()
                .name(NAME)
                .image("docker.io/library/eclipse-temurin:25-jre")
                // Not exec: a namespace's first process cannot be stopped from inside it.
                .command(List.of("sh", "-c", "while [ ! -f /tmp/ready ]; do sleep 1; done; "
                    + "java -jar /tmp/woodshed.jar --server.address=0.0.0.0"
                    + " --server.tomcat.accesslog.enabled=true --server.tomcat.accesslog.buffered=false"
                    + " --server.tomcat.accesslog.directory=/tmp --server.tomcat.accesslog.prefix=access"
                    + " --server.tomcat.accesslog.file-date-format= --server.tomcat.accesslog.rotate=false"
                    + " '--server.tomcat.accesslog.pattern=%r %s %B %{User-Agent}i'; sleep infinity"))))).execute();
        api.createNamespacedService(NAMESPACE, new V1Service()
            .metadata(new V1ObjectMeta().name(NAME))
            .spec(new V1ServiceSpec().selector(Map.of("app", NAME))
                .addPortsItem(new V1ServicePort().port(5050)))).execute();
        await().atMost(Duration.ofMinutes(10)).pollInterval(Duration.ofSeconds(2)).untilAsserted(() ->
            assertThat(api.readNamespacedPod(NAME, NAMESPACE).execute().getStatus().getPhase()).isEqualTo("Running"));
        woodshed.exec(Path.of(System.getProperty("orchard.e2e.woodshed-jar")),
            "cat >/tmp/woodshed.jar && touch /tmp/ready");
        await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(2)).ignoreExceptions()
            .untilAsserted(() -> assertThat(api.readNamespacedPodLog(NAME, NAMESPACE).execute())
                .contains("Started WoodshedApplication"));
        return woodshed;
    }

    /** One line per request: request line, status, bytes sent and user agent. */
    List<String> accessLog() throws IOException, InterruptedException {
        return exec(null, "cat /tmp/access.log 2>/dev/null || true").lines().toList();
    }

    /** Stops the process where it is: connections are still accepted, and nothing answers them. */
    void freeze() throws IOException, InterruptedException {
        signal("STOP");
    }

    void resume() throws IOException, InterruptedException {
        signal("CONT");
    }

    private void signal(String signal) throws IOException, InterruptedException {
        exec(null, "for p in /proc/[0-9]*; do [ \"$(cat $p/comm)\" != java ] || kill -" + signal + " ${p#/proc/}; done");
    }

    private String exec(Path stdin, String script) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("kubectl", "--kubeconfig",
            KubernetesPrerequisiteExtension.kubeconfig().toString(), "-n", NAMESPACE, "exec"));
        if (stdin != null) {
            command.add("-i");
        }
        command.addAll(List.of(NAME, "--", "sh", "-c", script));
        ProcessBuilder builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT);
        if (stdin != null) {
            builder.redirectInput(stdin.toFile());
        }
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(5, TimeUnit.MINUTES)).as("kubectl exec ended").isTrue();
        assertThat(process.exitValue()).as("kubectl exec %s", script).isZero();
        return output;
    }

    private void delete() throws ApiException {
        try {
            api.deleteNamespace(NAMESPACE).execute();
        } catch (ApiException e) {
            if (e.getCode() != 404) {
                throw e;
            }
        }
        await().atMost(Duration.ofMinutes(3)).until(() -> {
            try {
                api.readNamespace(NAMESPACE).execute();
                return false;
            } catch (ApiException e) {
                return e.getCode() == 404;
            }
        });
    }

    @Override
    public void close() throws ApiException {
        delete();
    }
}
