package dev.orchard.gateway.relay;

import dev.orchard.core.model.GatewayRoute;
import dev.orchard.core.model.RouteConnectionDetails.Pod;
import dev.orchard.gateway.config.GatewayProperties;
import dev.orchard.vine.KubernetesClients;
import dev.orchard.vine.KubernetesRetry;
import dev.orchard.vine.PodExec;
import dev.orchard.vine.PodRef;
import io.kubernetes.client.openapi.ApiClient;
import jakarta.annotation.PreDestroy;
import org.apache.sshd.server.command.Command;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** Relays sessions of pod routes, over one Kubernetes client that it builds and closes. */
@Component
class PodRelay {

    private final KubernetesRetry retry;
    private ApiClient client;

    PodRelay(GatewayProperties properties) {
        this.retry = properties.getKubernetes().retry();
    }

    Command command(GatewayRoute route, Pod pod, RelayCommand.Mode mode, String argument) {
        return new PodExecCommand(route, pod, mode, argument, this::exec);
    }

    private PodExec exec(PodRef pod) {
        return new PodExec(client(), pod, retry);
    }

    /**
     * The in-cluster or environment client, built on first use. Its WebSocket pings are off: an SSH
     * client that stops reading holds back the pod's output, and the pongs behind it, for as long as
     * it likes.
     */
    private synchronized ApiClient client() {
        if (client == null) {
            client = KubernetesClients.create(null, Duration.ZERO);
        }
        return client;
    }

    @PreDestroy
    synchronized void close() {
        if (client != null) {
            KubernetesClients.close(client);
        }
    }
}
