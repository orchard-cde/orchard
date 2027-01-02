package org.orchard.api.service;

import org.orchard.api.dto.AcornHealth;
import org.orchard.api.dto.GatewayKeyResponse;
import org.orchard.trellis.config.GatewayAddress;
import org.orchard.core.model.ContainerPlot;
import org.orchard.core.model.Cultivator;
import org.orchard.core.model.Fruit;
import org.orchard.core.model.GatewayRoute;
import org.orchard.core.model.RouteConnectionDetails;
import org.orchard.core.model.RouteConnectionDetails.Vm;
import org.orchard.core.model.Grove;
import org.orchard.core.model.FruitState;
import org.orchard.core.model.GroveState;
import org.orchard.core.model.PlotState;
import org.orchard.core.model.VmPlot;
import org.orchard.nursery.ProviderInstanceRegistry;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Internal API consumed by the SSH gateway (org.orchard.gateway). A grove is
 * routable only when it is FLOURISHING and either its VM plot is running (ROOTED) with a host, or
 * its container plot is ROOTED with a RIPE primary fruit that has a container id.
 */
@Service
public class GatewayGroveService {

    private final GroveService groveService;
    private final SshPublicKeyService sshPublicKeyService;
    private final CultivatorService cultivatorService;
    private final GatewayAddress gatewayAddress;
    private final ProviderInstanceRegistry registry;
    private final AcornHealthService acornHealth;

    public GatewayGroveService(GroveService groveService, SshPublicKeyService sshPublicKeyService,
                               CultivatorService cultivatorService, GatewayAddress gatewayAddress,
                               ProviderInstanceRegistry registry, AcornHealthService acornHealth) {
        this.acornHealth = acornHealth;
        this.gatewayAddress = gatewayAddress;
        this.registry = registry;
        this.groveService = groveService;
        this.sshPublicKeyService = sshPublicKeyService;
        this.cultivatorService = cultivatorService;
    }

    /** Returns the route for a grove that is routable, if any. */
    public Optional<GatewayRoute> resolveRoute(UUID groveId) {
        return groveService.getGrove(groveId).flatMap(this::route);
    }

    /** The single connection string for a grove: always through the gateway, present iff routable. */
    public Optional<String> connectionString(Grove grove) {
        if (!isRoutable(grove)) {
            return Optional.empty();
        }
        return Optional.of("ssh -p %d %s@%s".formatted(
            gatewayAddress.sshPort(), grove.id(), gatewayAddress.sshHost()));
    }

    /** The ssh_config block for a grove: always through the gateway, present iff routable. */
    public Optional<String> sshConfig(Grove grove) {
        if (!isRoutable(grove)) {
            return Optional.empty();
        }
        return Optional.of("""
            # Orchard Grove: %s
            Host orchard-%s
              HostName %s
              Port %d
              User %s
            """.formatted(grove.name().replaceAll("\\p{Cntrl}", " "), grove.name().replaceAll("[^a-zA-Z0-9-]", "-"),
            gatewayAddress.sshHost(), gatewayAddress.sshPort(), grove.id()));
    }

    /** Whether an acorn daemon may connect for a grove, independent of routability. */
    public enum AgentAccess {
        ALLOWED, CLEARED, UNKNOWN
    }

    /**
     * Whether an acorn daemon may connect for this grove. Unlike a route this
     * does not require FLOURISHING — acorn connects while the grove is still
     * growing — but a grove being cleared, cleared, or orphaned must not hold
     * a live connection, and an unknown grove has no agent at all.
     */
    public AgentAccess agentAccess(UUID groveId) {
        return groveService.getGrove(groveId)
            .map(grove -> switch (grove.state()) {
                case CLEARING, CLEARED, ORPHANED -> AgentAccess.CLEARED;
                default -> AgentAccess.ALLOWED;
            })
            .orElse(AgentAccess.UNKNOWN);
    }

    /** Records what the gateway says about the grove's daemon; false for an unknown grove. */
    public boolean reportAgentConnection(UUID groveId, boolean connected) {
        if (!exists(groveId)) {
            return false;
        }
        acornHealth.report(groveId, connected);
        return true;
    }

    /** The grove's acorn health, or null where acorn does not apply. */
    public AcornHealth acornHealth(Grove grove) {
        return acornHealth.health(grove);
    }

    /** True when a grove with the given id exists (regardless of readiness). */
    public boolean exists(UUID groveId) {
        return groveService.getGrove(groveId).isPresent();
    }

    /** Registered SSH public keys for a cultivator, for gateway key matching. */
    public List<GatewayKeyResponse> listKeys(UUID cultivatorId) {
        return sshPublicKeyService.listForCultivator(cultivatorId).stream()
            .map(k -> new GatewayKeyResponse(k.id(), k.name(), k.publicKey(), k.fingerprint()))
            .toList();
    }

    /**
     * Returns the route only when the grove is routable AND owned by the
     * cultivator identified by {@code email}.
     */
    public Optional<GatewayRoute> authorizeOwner(UUID groveId, String email) {
        Optional<GatewayRoute> route = resolveRoute(groveId);
        if (route.isEmpty()) {
            return Optional.empty();
        }
        Optional<Cultivator> owner = cultivatorService.findByEmail(email);
        if (owner.isEmpty() || !owner.get().id().equals(route.get().cultivatorId())) {
            return Optional.empty();
        }
        return route;
    }

    boolean isRoutable(Grove grove) {
        return route(grove).isPresent();
    }

    private Optional<GatewayRoute> route(Grove grove) {
        if (grove.state() != GroveState.FLOURISHING) {
            return Optional.empty();
        }
        if (grove.plot() instanceof ContainerPlot container) {
            return containerRoute(grove, container);
        }
        return grove.sshReachableVm().map(vm -> response(grove, new Vm(vm.host(), vm.sshPort())));
    }

    private Optional<GatewayRoute> containerRoute(Grove grove, ContainerPlot container) {
        Fruit fruit = grove.primaryFruit();
        if (container.state() != PlotState.ROOTED || fruit == null
            || fruit.state() != FruitState.RIPE || fruit.containerId() == null) {
            return Optional.empty();
        }
        return Optional.of(response(grove, registry.provider(container.providerId()).route(container, fruit)));
    }

    private static GatewayRoute response(Grove grove, RouteConnectionDetails details) {
        return new GatewayRoute(grove.id(), grove.cultivatorId(), grove.state().name(), details);
    }
}
