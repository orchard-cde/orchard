package dev.orchard.vine;

import dev.orchard.core.model.ContainerPlot;
import dev.orchard.core.model.EngineContainerPlot;
import dev.orchard.core.model.PodPlot;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * {@link Vine} for container-backed groves: runs commands inside the fruit, with
 * {@code <runtime> exec} driven through a command runner that reaches the plot's engine, or with
 * {@link ContainerExec#ENTER} through a runner that is inside the grove pod.
 *
 * <p>On an engine the container is resolved by plot label on every call, so a recreated fruit is found
 * without the vine holding a stale container id. Commands run as the plot's remote user when it has one,
 * so files they write in the workspace are not owned by the fruit's root.
 */
public final class ContainerVine implements Vine {

    private static final long DEFAULT_TIMEOUT_SECONDS = 60;

    private final CommandRunner runner;

    /** {@code host} reaches the plot's engine, or is inside its pod. */
    public ContainerVine(ContainerPlot plot, CommandRunner host) {
        Fruit fruit = switch (plot) {
            case EngineContainerPlot engine -> () -> labelled(engine.runtime().cli(), engine.id(), host);
            case PodPlot _ -> ContainerExec::inPod;
        };
        this.runner = new ExecRunner(fruit, plot.remoteUser(), host);
    }

    @Override
    public CommandRunner commands() {
        return runner;
    }

    private static ContainerExec labelled(String cli, UUID plotId, CommandRunner engine)
            throws IOException, InterruptedException {
        String containerId = ContainerLabels.containerIds(engine, cli, plotId, false, DEFAULT_TIMEOUT_SECONDS)
            .stream().findFirst()
            .orElseThrow(() -> new IOException("no running fruit for plot " + plotId));
        return ContainerExec.of(cli, containerId);
    }

    /** Finds the fruit to exec into. */
    private interface Fruit {
        ContainerExec exec() throws IOException, InterruptedException;
    }

    private record ExecRunner(Fruit fruit, String remoteUser, CommandRunner host)
            implements CommandRunner {

        @Override
        public String execute(String command) throws IOException, InterruptedException {
            return execute(command, DEFAULT_TIMEOUT_SECONDS);
        }

        @Override
        public String execute(String command, long timeoutSeconds) throws IOException, InterruptedException {
            return host.execute(execCommand(command), timeoutSeconds);
        }

        @Override
        public String execute(String command, byte[] stdin, long timeoutSeconds)
                throws IOException, InterruptedException {
            return host.execute(execCommand(command, true), stdin, timeoutSeconds);
        }

        @Override
        public void executeStreaming(String command, Consumer<String> lineConsumer, long timeoutSeconds)
                throws IOException, InterruptedException {
            host.executeStreaming(execCommand(command), lineConsumer, timeoutSeconds);
        }

        @Override
        public Optional<String> readFile(String path) {
            try {
                String content = execute("cat " + ShellQuote.quote(path));
                return content.isEmpty() ? Optional.empty() : Optional.of(content);
            } catch (IOException e) {
                return Optional.empty();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }

        private String execCommand(String command) throws IOException, InterruptedException {
            return execCommand(command, false);
        }

        private String execCommand(String command, boolean stdin) throws IOException, InterruptedException {
            return fruit.exec().user(remoteUser).interactive(stdin, false).shell(command).commandLine();
        }
    }
}
