package dev.orchard.nursery;

import dev.orchard.core.model.EngineContainerPlot;
import dev.orchard.core.model.Fruit;
import dev.orchard.core.model.Plot;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.SeedlingSpec;
import dev.orchard.core.model.PlotSizes;
import dev.orchard.core.model.PodPlot;
import dev.orchard.core.model.ProviderType;
import dev.orchard.core.model.RouteConnectionDetails;
import dev.orchard.core.model.VmPlot;
import dev.orchard.vine.CommandRunner;
import dev.orchard.vine.ExecTarget;
import dev.orchard.vine.Vine;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * One provider per configured instance of a substrate, owning every interaction with it: acquiring it, growing fruit on it,
 * tearing it down, and reaching into it.
 *
 * <p>Deliberately granular rather than a single end-to-end {@code plant(Grove, Seed)}. Grove-level
 * orchestration — state transitions, event publishing, persistence — stays in {@code GroveService};
 * moving it here would change behaviour rather than just adapt the substrate. The
 * end-to-end shape is revisited once a second substrate exists to justify it. See issue #86.
 *
 * <p>{@link Plot} is sealed. A provider that supports only one substrate narrows the plot it is
 * handed and refuses the others with {@link IllegalArgumentException}.
 */
public interface GroveProvider {

    /** The id of the provider instance this provider was built from. */
    UUID id();

    /** The provider instance's name. */
    String name();

    ProviderType type();

    boolean isAvailable();

    /** Override when this provider's substrate sizes differently from {@link PlotSizes#DEFAULT}. */
    default PlotSizes sizes() {
        return PlotSizes.DEFAULT;
    }

    /**
     * Reserves a plot for a seedling: a new {@code GERMINATING} plot with a fresh id and this
     * provider's id, sized from the seedling spec. Synchronous and acquires nothing;
     * {@link #plantSubstrate} acquires the substrate.
     */
    Plot reserve(UUID groveId, SeedlingSpec seedlingSpec);

    /** Acquires the substrate. Resolves to ROOTED on success, BLIGHTED on failure. */
    CompletableFuture<Plot> plantSubstrate(Plot draft);

    /**
     * Powers a {@link PlotState#DORMANT} plot back on over its existing disk; callers pass only
     * DORMANT plots ({@code GroveService.startGrove} enforces it). The future
     * resolves to the plot {@link PlotState#ROOTED} with a refreshed endpoint once it is reachable,
     * and completes exceptionally if it could not be started.
     */
    CompletableFuture<Plot> water(Plot plot);

    /**
     * Powers a plot off, keeping its disk. The future resolves to the plot
     * {@link PlotState#DORMANT} only once the substrate is confirmed powered off, and completes
     * exceptionally otherwise; callers must then treat the plot as possibly still running.
     */
    CompletableFuture<Plot> dormant(Plot plot);

    /**
     * True when a plot that inspects {@link PlotState#DORMANT} may still hold compute, so callers
     * meaning to power it off must call {@link #dormant} all the same.
     */
    default boolean dormantMayHoldCompute() {
        return false;
    }

    /**
     * How a client outside this provider reaches the fruit of a container grove.
     *
     * @throws UnsupportedOperationException if this provider's groves are not containers
     */
    default RouteConnectionDetails route(Plot plot, Fruit fruit) {
        throw new UnsupportedOperationException(type() + " groves have no container route");
    }

    /**
     * Releases the substrate (e.g. terminates the underlying VM/instance).
     *
     * <p>The returned future completes exceptionally if the substrate could not be released.
     * Callers must treat that as "the resource may still exist" — never assume the substrate is
     * gone just because this method was called.
     */
    CompletableFuture<Void> uproot(Plot plot);

    CompletableFuture<Plot> inspect(Plot plot);

    /**
     * Releases whatever a plant holds only until its fruit is grown. Called when a plant fails before
     * {@link #growFruit} or in {@link #plantSubstrate}; the plot and its disk are kept. Does not throw.
     */
    default void abandonPlant(Plot plot) {
    }

    /** Materializes one fruit on an already-planted substrate. */
    CompletableFuture<Fruit> growFruit(Plot plot, Fruit fruit);

    /**
     * Removes one fruit's container from an already-planted substrate.
     *
     * <p>The returned future completes exceptionally if the container could not be removed.
     * Callers must treat that as "the resource may still exist" — never assume the container is
     * gone just because this method was called.
     */
    CompletableFuture<Void> compostFruit(Plot plot, Fruit fruit);

    /**
     * Stops one fruit's containers without removing them, so {@link #ripenFruit} can start the
     * same containers again.
     *
     * <p>The returned future completes exceptionally if any container could not be stopped.
     */
    CompletableFuture<Fruit> pickFruit(Plot plot, Fruit fruit);

    /**
     * Starts a picked fruit's containers again and re-runs its post-start hook.
     *
     * <p>The returned future completes exceptionally if any container could not be started. A
     * failing post-start hook is logged and does not fail it.
     */
    CompletableFuture<Fruit> ripenFruit(Plot plot, Fruit fruit);

    /**
     * How to reach into this grove's workload. Available before the substrate is routable for a
     * VM — provisioning and diagnostic callers depend on that. For a container plot it needs a
     * running fruit.
     */
    Vine vine(Plot plot);

    /**
     * The channel to where the container and devcontainer CLIs run and the workspace lives: the VM
     * itself, or the local machine for a container plot.
     */
    CommandRunner host(Plot plot);

    /** The {@link #host} channel bundled with its workspace path, plot id and container runtime. */
    ExecTarget execTarget(Plot plot);

    /** The workspace folder as seen by the {@link #host} channel. */
    String workspacePath(Plot plot);

    /**
     * Verifies the devcontainer CLI on the substrate. Called after the substrate is reachable and
     * cloud-init has finished; see issue #148.
     *
     * @throws SeedlingProvisioningException if the CLI is missing or the version mismatches
     */
    void verifyDevcontainerCli(Plot plot, String expectedVersion);

    /**
     * Verifies the devcontainer CLI is installed and matches the expected version on the plot.
     *
     * <p>Called by the orchestrating caller (e.g. {@code GroveService}) after the plot has
     * already reached {@code ROOTED} and cloud-init has finished — not by the provider during
     * {@link #plantSubstrate}. Cloud-init may still be installing the CLI when
     * {@code plantSubstrate()} returns a ROOTED, so verifying any earlier would race a legitimate
     * in-progress install. See issue #148.
     *
     * <p>{@link #verifyDevcontainerCli(Plot, String)} delegates here with an explicit
     * {@link CommandRunner} obtained from its {@link #host}. This static is the sole production
     * path — it takes the {@link CommandRunner} as a plain per-call argument, the same seam
     * {@link DevcontainerCli} uses.
     *
     * @throws SeedlingProvisioningException if the CLI is missing or the version mismatches.
     */
    static void verifyDevcontainerCli(Plot plot, String expectedVersion, CommandRunner runner) {
        try {
            String version = runner.execute("devcontainer --version").trim();
            if (!expectedVersion.equals(version)) {
                throw new SeedlingProvisioningException(
                    "devcontainer CLI version mismatch on plot " + plot.id()
                        + ": expected " + expectedVersion + ", got " + version);
            }
        } catch (SeedlingProvisioningException sse) {
            throw sse;
        } catch (Exception e) {
            String remedy = switch (plot) {
                case VmPlot vm -> "check cloud-init logs";
                case PodPlot pod -> "check that the builder image can install packages";
                case EngineContainerPlot engine ->
                    "install it with: npm install -g @devcontainers/cli@" + expectedVersion;
            };
            throw new SeedlingProvisioningException(
                "Plot " + plot.id() + " missing devcontainer CLI — " + remedy, e);
        }
    }
}
