package org.orchard.vine;

import org.orchard.core.model.ContainerRuntime;

import java.util.UUID;

/**
 * Where to run something, and which plot it belongs to. Substrate-neutral: a VM-backed provider
 * builds one from a seedling's endpoint, a container-backed one from a container handle, and
 * nothing downstream of here can tell the difference.
 *
 * @param runner        the command channel, running where the container and devcontainer CLIs live, or
 *                      inside the grove when there is no {@code runtime}
 * @param workspacePath the absolute path the repository is checked out at on that channel
 * @param targetId      the plot's id; every fruit container grown here is labelled with it
 *                      ({@link ContainerLabels#label}), and inspect, the vine and uproot find the
 *                      plot's containers by that label, so it must be the real plot id
 * @param runtime       the container runtime whose CLI the channel invokes; null when the runner's
 *                      host is the grove itself
 * @param gatewayAlias  whether fruit containers grown here must be able to resolve the engine host's
 *                      alias, so an in-grove acorn daemon can dial the gateway; true only for engine
 *                      container plots while acorn is enabled
 */
public record ExecTarget(CommandRunner runner, String workspacePath, UUID targetId, ContainerRuntime runtime,
                         boolean gatewayAlias) {

    public ExecTarget(CommandRunner runner, String workspacePath, UUID targetId, ContainerRuntime runtime) {
        this(runner, workspacePath, targetId, runtime, false);
    }

    /** The exec that runs a command in the fruit {@code containerId} over {@link #runner}. */
    public ContainerExec containerExec(String containerId) {
        return runtime == null ? ContainerExec.inPod() : ContainerExec.of(runtime.cli(), containerId);
    }
}
