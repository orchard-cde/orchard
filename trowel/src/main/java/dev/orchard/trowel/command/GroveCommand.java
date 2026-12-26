package dev.orchard.trowel.command;

import dev.orchard.core.model.SeedSpec;
import dev.orchard.trowel.Trowel;
import dev.orchard.trowel.client.OrchardClient;
import dev.orchard.trowel.client.OrchardClient.GroveResponse;
import dev.orchard.trowel.ssh.SshKeyPaths;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;

@Command(
    name = "grove",
    description = "Manage groves (development workspaces)",
    subcommands = {
        GroveCommand.Plant.class,
        GroveCommand.ListGroves.class,
        GroveCommand.Show.class,
        GroveCommand.Stop.class,
        GroveCommand.Start.class,
        GroveCommand.Clear.class,
        GroveCommand.Connect.class
    }
)
public class GroveCommand implements Callable<Integer> {

    @ParentCommand
    Trowel parent;

    @Override
    public Integer call() {
        CommandLine.usage(this, System.out);
        return 0;
    }

    @Command(name = "plant", description = "Plant a new grove from a repository")
    public static class Plant implements Callable<Integer> {

        @ParentCommand
        GroveCommand parent;

        @Parameters(index = "0", description = "Repository URL (e.g., https://github.com/user/repo)")
        String repositoryUrl;

        @Option(names = {"-b", "--branch"}, description = "Branch name", defaultValue = "main")
        String branch;

        @Option(names = {"-n", "--name"}, description = "Grove name")
        String name;

        @Option(names = {"-m", "--machine"}, description = "Machine size: small, medium, large", defaultValue = "small")
        String machineSize;

        @Option(names = {"-s", "--spec"},
            description = "Workspace config to use when a repo ships both formats: "
                + "auto (default; devcontainer.json wins), devcontainer, or devfile",
            defaultValue = "auto")
        String spec;

        @Option(names = {"-p", "--provider"},
            description = "Provider instance (name or id) to plant on; defaults to the default instance")
        String provider;

        @Override
        public Integer call() {
            try {
                // Validate against the single source of truth in :core; reject bad values early.
                // The server re-parses case-insensitively, so the raw flag can go over the wire as-is.
                try {
                    SeedSpec.fromFlag(spec);
                } catch (IllegalArgumentException e) {
                    System.err.println(e.getMessage());
                    return 1;
                }

                System.out.println("\u001B[1;32mPlanting grove...\u001B[0m");
                System.out.println("  Repository: " + repositoryUrl);
                System.out.println("  Branch: " + branch);
                System.out.println("  Machine: " + machineSize);
                System.out.println("  Spec: " + spec);
                System.out.println();

                OrchardClient client = new OrchardClient(
                    parent.parent.getServerUrl(),
                    parent.parent.getAuthProvider()
                );

                GroveResponse grove = client.plantGrove(repositoryUrl, branch, name, machineSize, spec, provider);
                printGrove(grove);

                System.out.println();
                System.out.println("Grove is being planted. Use 'trowel grove show " + grove.id() + "' to check status.");

                return 0;
            } catch (Exception e) {
                System.err.println("Failed to plant grove: " + e.getMessage());
                return 1;
            }
        }
    }

    @Command(name = "list", aliases = {"ls"}, description = "List all groves")
    public static class ListGroves implements Callable<Integer> {

        @ParentCommand
        GroveCommand parent;

        @Option(names = {"-a", "--all"}, description = "Show all groves including cleared")
        boolean showAll;

        @Override
        public Integer call() {
            try {
                OrchardClient client = new OrchardClient(
                    parent.parent.getServerUrl(),
                    parent.parent.getAuthProvider()
                );

                List<GroveResponse> groves = client.listGroves();

                if (groves.isEmpty()) {
                    System.out.println("No groves found. Plant one with 'trowel grove plant <repo-url>'");
                    return 0;
                }

                System.out.println();
                System.out.printf("%-36s  %-12s  %-20s  %-15s%n", "ID", "STATE", "NAME", "BRANCH");
                System.out.println("-".repeat(90));

                for (GroveResponse grove : groves) {
                    if (!showAll && "CLEARED".equals(grove.state())) {
                        continue;
                    }
                    String stateIcon = getStateIcon(grove.state());
                    System.out.printf("%-36s  %s %-10s  %-20s  %-15s%n",
                        grove.id(),
                        stateIcon,
                        grove.state(),
                        truncate(grove.name(), 20),
                        grove.branch()
                    );
                }
                System.out.println();

                return 0;
            } catch (Exception e) {
                System.err.println("Failed to list groves: " + e.getMessage());
                return 1;
            }
        }
    }

    @Command(name = "show", description = "Show details of a grove")
    public static class Show implements Callable<Integer> {

        @ParentCommand
        GroveCommand parent;

        @Parameters(index = "0", description = "Grove ID")
        UUID groveId;

        @Override
        public Integer call() {
            try {
                OrchardClient client = new OrchardClient(
                    parent.parent.getServerUrl(),
                    parent.parent.getAuthProvider()
                );

                GroveResponse grove = client.getGrove(groveId);
                printGrove(grove);

                return 0;
            } catch (Exception e) {
                System.err.println("Failed to get grove: " + e.getMessage());
                return 1;
            }
        }
    }

    @Command(name = "clear", description = "Clear (delete) a grove")
    public static class Clear implements Callable<Integer> {

        @ParentCommand
        GroveCommand parent;

        @Parameters(index = "0", description = "Grove ID")
        UUID groveId;

        @Option(names = {"-f", "--force"}, description = "Force clear without confirmation")
        boolean force;

        @Override
        public Integer call() {
            try {
                if (!force) {
                    System.out.print("Are you sure you want to clear grove " + groveId + "? [y/N] ");
                    int response = System.in.read();
                    if (response != 'y' && response != 'Y') {
                        System.out.println("Cancelled.");
                        return 0;
                    }
                }

                OrchardClient client = new OrchardClient(
                    parent.parent.getServerUrl(),
                    parent.parent.getAuthProvider()
                );

                client.clearGrove(groveId);
                System.out.println("Grove " + groveId + " has been cleared.");

                return 0;
            } catch (Exception e) {
                System.err.println("Failed to clear grove: " + e.getMessage());
                return 1;
            }
        }
    }

    @Command(name = "stop", description = "Stop a grove (transitions to DORMANT)")
    public static class Stop implements Callable<Integer> {

        @ParentCommand
        GroveCommand parent;

        @Parameters(index = "0", description = "Grove ID")
        UUID groveId;

        @Override
        public Integer call() {
            try {
                OrchardClient client = new OrchardClient(
                    parent.parent.getServerUrl(),
                    parent.parent.getAuthProvider()
                );

                GroveResponse grove = client.stopGrove(groveId);
                System.out.println("Grove " + grove.name() + " is stopping.");
                printGrove(grove);

                return 0;
            } catch (Exception e) {
                System.err.println("Failed to stop grove: " + e.getMessage());
                return 1;
            }
        }
    }

    @Command(name = "start", description = "Start a dormant grove")
    public static class Start implements Callable<Integer> {

        @ParentCommand
        GroveCommand parent;

        @Parameters(index = "0", description = "Grove ID")
        UUID groveId;

        @Override
        public Integer call() {
            try {
                OrchardClient client = new OrchardClient(
                    parent.parent.getServerUrl(),
                    parent.parent.getAuthProvider()
                );

                GroveResponse grove = client.startGrove(groveId);
                System.out.println("Grove " + grove.name() + " is starting up.");
                printGrove(grove);

                return 0;
            } catch (Exception e) {
                System.err.println("Failed to start grove: " + e.getMessage());
                return 1;
            }
        }
    }

    @Command(name = "connect", aliases = {"ssh"}, description = "Connect to a grove via SSH")
    public static class Connect implements Callable<Integer> {

        @ParentCommand
        GroveCommand parent;

        @Parameters(index = "0", description = "Grove ID")
        UUID groveId;

        @Override
        public Integer call() {
            try {
                OrchardClient client = new OrchardClient(
                    parent.parent.getServerUrl(),
                    parent.parent.getAuthProvider()
                );

                GroveResponse grove = client.getGrove(groveId);

                if (!"FLOURISHING".equals(grove.state())) {
                    System.err.println("Grove is not ready (state: " + grove.state() + ")");
                    return 1;
                }

                if (grove.sshConnectionString() == null) {
                    System.err.println("SSH connection not available for this grove");
                    return 1;
                }

                List<String> argv;
                try {
                    argv = connectArgv(grove.sshConnectionString(), SshKeyPaths.keysDir(), parent.parent.getSshKeyName());
                } catch (IllegalStateException e) {
                    System.err.println(e.getMessage());
                    return 1;
                }

                System.out.println("Connecting to grove: " + grove.name());
                System.out.println("Command: " + String.join(" ", argv));
                System.out.println();

                ProcessBuilder pb = new ProcessBuilder(argv);
                pb.inheritIO();
                Process process = pb.start();
                return process.waitFor();

            } catch (Exception e) {
                System.err.println("Failed to connect: " + e.getMessage());
                return 1;
            }
        }
    }

    static List<String> connectArgv(String connectionString, Path keysDir, String keyName) {
        Path key = keyName == null ? null : keysDir.resolve(keyName);
        if (key == null || !Files.isRegularFile(key)) {
            throw new IllegalStateException("no SSH key provisioned for this target; run: trowel ssh-key add");
        }
        List<String> parts = new ArrayList<>(List.of(connectionString.split(" ")));
        // accept-new trusts a grove's host key on first contact but still fails if a known key changes,
        // so the connect never blocks on an interactive host-key prompt.
        parts.addAll(1, List.of("-i", key.toString(), "-o", "IdentitiesOnly=yes",
            "-o", "StrictHostKeyChecking=accept-new"));
        return parts;
    }

    static void printPlot(OrchardClient.PlotInfo plot) {
        System.out.println();
        boolean vm = "VM".equals(plot.kind());
        System.out.println(vm ? "  Plot (VM):" : "  Plot (container):");
        System.out.println("    State:     " + plot.state());
        String providerLabel = plot.providerName() != null ? plot.providerName() : String.valueOf(plot.providerId());
        System.out.println("    Provider:  " + providerLabel + " (" + (vm ? "vm" : "container") + ")");
        if (vm) {
            if (plot.host() != null) {
                System.out.println("    Host:      " + plot.host()
                    + (plot.sshPort() != null ? ":" + plot.sshPort() : ""));
            }
        } else if (plot.runtime() != null) {
            System.out.println("    Runtime:   " + plot.runtime());
        }
        var resources = new ArrayList<String>();
        if (plot.cpuCores() != null) resources.add(plot.cpuCores() + " CPU");
        if (plot.memoryMb() != null) resources.add(plot.memoryMb() + " MB RAM");
        if (plot.diskGb() != null) resources.add(plot.diskGb() + " GB disk");
        if (!resources.isEmpty()) {
            System.out.println("    Resources: " + String.join(", ", resources));
        }
    }

    static void printGrove(GroveResponse grove) {
        System.out.println();
        System.out.println("Grove: " + grove.name());
        System.out.println("-".repeat(50));
        System.out.println("  ID:          " + grove.id());
        System.out.println("  State:       " + getStateIcon(grove.state()) + " " + grove.state());
        if (grove.failureReason() != null) {
            System.out.println("  Reason:      " + grove.failureReason());
        }
        System.out.println("  Repository:  " + grove.repositoryUrl());
        System.out.println("  Branch:      " + grove.branch());
        if (grove.commitSha() != null) {
            System.out.println("  Commit:      " + grove.commitSha());
        }
        System.out.println("  Planted:     " + grove.plantedAt());

        if (grove.plot() != null) {
            printPlot(grove.plot());
        }

        if (grove.fruits() != null && !grove.fruits().isEmpty()) {
            System.out.println();
            if (grove.fruits().size() == 1) {
                var fruit = grove.fruits().getFirst();
                System.out.println("  Fruit (Container):");
                System.out.println("    State:     " + fruit.state());
                System.out.println("    Name:      " + fruit.containerName());
                if (fruit.serviceName() != null) {
                    System.out.println("    Service:   " + fruit.serviceName());
                }
                if (fruit.containerId() != null) {
                    System.out.println("    ID:        " + shortId(fruit.containerId()));
                }
            } else {
                System.out.println("  Fruits (" + grove.fruits().size() + " containers):");
                for (int i = 0; i < grove.fruits().size(); i++) {
                    var fruit = grove.fruits().get(i);
                    String label = i == 0 ? " (primary)" : "";
                    System.out.println("    [" + (i + 1) + "]" + label + " " +
                        (fruit.serviceName() != null ? fruit.serviceName() : fruit.containerName()));
                    System.out.println("        State:     " + fruit.state());
                    if (fruit.containerId() != null) {
                        System.out.println("        ID:        " + shortId(fruit.containerId()));
                    }
                }
            }
        }

        if (grove.missingSecrets() != null && !grove.missingSecrets().isEmpty()) {
            System.out.println();
            System.out.println("  Missing secrets (stored values reach the grove on its next start):");
            for (var warning : grove.missingSecrets()) {
                var line = new StringBuilder("    ").append(warning.name());
                if (warning.description() != null) {
                    line.append("  -  ").append(warning.description());
                }
                if (warning.documentationUrl() != null) {
                    line.append("  ").append(warning.documentationUrl());
                }
                System.out.println(line);
            }
        }

        if (grove.sshConnectionString() != null) {
            System.out.println();
            System.out.println("  Connect: " + grove.sshConnectionString());
        }
    }

    /** A container's id as docker shortens it; a pod's {@code namespace/name} is kept whole. */
    private static String shortId(String containerId) {
        return containerId.contains("/") || containerId.length() <= 12 ? containerId : containerId.substring(0, 12);
    }

    private static String getStateIcon(String state) {
        return switch (state) {
            case "PREPARING", "PLANTING", "GROWING" -> "\u23F3"; // hourglass
            case "FLOURISHING" -> "\u2705"; // green check
            case "DORMANT" -> "\uD83D\uDCA4"; // zzz
            case "CLEARING", "CLEARED" -> "\uD83D\uDDD1"; // wastebasket
            case "BLIGHTED" -> "\u274C"; // red x
            case "ORPHANED" -> "\u26A0"; // warning sign \u2014 needs operator attention
            default -> "\u2753"; // question mark
        };
    }

    private static String truncate(String str, int maxLen) {
        if (str == null) {
            return "";
        }
        return str.length() <= maxLen ? str : str.substring(0, maxLen - 3) + "...";
    }
}
