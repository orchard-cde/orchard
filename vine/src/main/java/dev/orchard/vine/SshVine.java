package dev.orchard.vine;

import dev.orchard.core.model.VmPlot;

import java.nio.file.Path;

/**
 * {@link Vine} for VM-backed groves: reaches the substrate over SSH.
 *
 * <p>Callers build a fresh vine per operation and call {@link #commands()} once: a vine captures
 * the plot's endpoint at construction, and that endpoint changes across water/inspect cycles.
 */
public final class SshVine implements Vine {

    private final CommandRunner runner;

    public SshVine(VmPlot plot, Path sshKeyPath) {
        this.runner = new SshExecutor(plot.host(), plot.sshPort(), plot.id(), sshKeyPath);
    }

    @Override
    public CommandRunner commands() {
        return runner;
    }
}
