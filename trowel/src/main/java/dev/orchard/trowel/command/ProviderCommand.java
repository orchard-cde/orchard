package dev.orchard.trowel.command;

import dev.orchard.trowel.Trowel;
import dev.orchard.trowel.client.OrchardClient;
import dev.orchard.trowel.client.OrchardClient.ProviderInstanceRequest;
import dev.orchard.trowel.client.OrchardClient.ProviderInstanceResponse;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;

@CommandLine.Command(
    name = "provider",
    description = "Manage provider instances",
    subcommands = {
        ProviderCommand.List.class,
        ProviderCommand.Show.class,
        ProviderCommand.Add.class,
        ProviderCommand.Edit.class,
        ProviderCommand.Remove.class
    }
)
public class ProviderCommand implements Callable<Integer> {

    @CommandLine.ParentCommand
    Trowel parent;

    @Override
    public Integer call() {
        CommandLine.usage(this, System.out);
        return 0;
    }

    private OrchardClient client() {
        return new OrchardClient(parent.getServerUrl(), parent.getAuthProvider());
    }

    private static Optional<ProviderInstanceResponse> resolve(
            OrchardClient client, CommandLine.Model.CommandSpec spec, String idOrName)
            throws IOException, InterruptedException {
        UUID id = canonicalUuid(idOrName);
        if (id != null) {
            return Optional.of(client.getProvider(id));
        }
        Optional<ProviderInstanceResponse> named = client.listProviders().stream()
            .filter(p -> p.name().equals(idOrName))
            .findFirst();
        if (named.isEmpty()) {
            badArgument(spec, "no provider instance named '" + idOrName + "'");
        }
        return named;
    }

    private static UUID canonicalUuid(String input) {
        try {
            UUID parsed = UUID.fromString(input);
            return parsed.toString().equalsIgnoreCase(input) ? parsed : null;
        } catch (IllegalArgumentException notUuid) {
            return null;
        }
    }

    private static int failed(String verb, Exception e) {
        if (e instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
        System.err.println("Failed to " + verb + " provider instance: " + e.getMessage());
        return 1;
    }

    private static int badArgument(CommandLine.Model.CommandSpec spec, String message) {
        System.err.println(message);
        spec.commandLine().usage(System.err);
        return 2;
    }

    @CommandLine.Command(name = "list", aliases = {"ls"}, description = "List provider instances")
    public static class List implements Callable<Integer> {

        @CommandLine.ParentCommand
        ProviderCommand parent;

        @Override
        public Integer call() {
            try {
                java.util.List<ProviderInstanceResponse> providers = parent.client().listProviders();
                if (providers.isEmpty()) {
                    System.out.println("No provider instances. Use 'provider add' to create one.");
                    return 0;
                }
                for (ProviderInstanceResponse p : providers) {
                    System.out.println(p.id() + "  " + p.name() + "  " + p.type());
                }
                return 0;
            } catch (IOException | InterruptedException e) {
                return failed("list", e);
            }
        }
    }

    @CommandLine.Command(name = "show", description = "Show a provider instance and its config")
    public static class Show implements Callable<Integer> {

        @CommandLine.ParentCommand
        ProviderCommand parent;

        @CommandLine.Spec
        CommandLine.Model.CommandSpec spec;

        @CommandLine.Parameters(index = "0", paramLabel = "<id-or-name>", description = "Provider instance id or name")
        String idOrName;

        @Override
        public Integer call() {
            try {
                Optional<ProviderInstanceResponse> found = resolve(parent.client(), spec, idOrName);
                if (found.isEmpty()) {
                    return 2;
                }
                ProviderInstanceResponse p = found.get();
                System.out.println("id: " + p.id());
                System.out.println("name: " + p.name());
                System.out.println("type: " + p.type());
                System.out.println("created: " + p.createdAt());
                System.out.println("updated: " + p.updatedAt());
                System.out.println(ConfigArgs.toPrettyJson(p.config()));
                return 0;
            } catch (IOException | InterruptedException e) {
                return failed("show", e);
            }
        }
    }

    @CommandLine.Command(name = "add", description = "Create a provider instance")
    public static class Add implements Callable<Integer> {

        @CommandLine.ParentCommand
        ProviderCommand parent;

        @CommandLine.Spec
        CommandLine.Model.CommandSpec spec;

        @CommandLine.Option(names = "--type", required = true, description = "Provider type id, e.g. container or aws-ec2")
        String type;

        @CommandLine.Option(names = "--name", required = true, description = "Unique instance name")
        String name;

        @CommandLine.Option(names = "--config", paramLabel = "KEY=VALUE",
            description = "Config entry; dotted keys nest, an empty value is null (repeatable)")
        java.util.List<String> pairs = new java.util.ArrayList<>();

        @CommandLine.Option(names = "--config-file", description = "JSON object to start the config from")
        Path configFile;

        @Override
        public Integer call() {
            Map<String, Object> config;
            try {
                config = ConfigArgs.parse(pairs, configFile == null ? Map.of() : ConfigArgs.readFile(configFile));
            } catch (IllegalArgumentException e) {
                return badArgument(spec, e.getMessage());
            }
            try {
                ProviderInstanceResponse created =
                    parent.client().createProvider(new ProviderInstanceRequest(name, type, config));
                System.out.println("Created provider instance " + created.id());
                return 0;
            } catch (IOException | InterruptedException e) {
                return failed("create", e);
            }
        }
    }

    @CommandLine.Command(name = "edit", description = "Rename a provider instance or change its config")
    public static class Edit implements Callable<Integer> {

        @CommandLine.ParentCommand
        ProviderCommand parent;

        @CommandLine.Spec
        CommandLine.Model.CommandSpec spec;

        @CommandLine.Parameters(index = "0", paramLabel = "<id-or-name>", description = "Provider instance id or name")
        String idOrName;

        @CommandLine.Option(names = "--name", description = "New instance name")
        String name;

        @CommandLine.Option(names = "--config", paramLabel = "KEY=VALUE",
            description = "Config entry overlaid on the stored config; dotted keys nest, an empty value is null (repeatable)")
        java.util.List<String> pairs = new java.util.ArrayList<>();

        @CommandLine.Option(names = "--config-file", description = "JSON object that replaces the stored config")
        Path configFile;

        @Override
        public Integer call() {
            try {
                OrchardClient client = parent.client();
                Optional<ProviderInstanceResponse> found = resolve(client, spec, idOrName);
                if (found.isEmpty()) {
                    return 2;
                }
                ProviderInstanceResponse current = found.get();
                Map<String, Object> config;
                try {
                    Map<String, Object> base = configFile == null ? current.config() : ConfigArgs.readFile(configFile);
                    config = ConfigArgs.parse(pairs, base);
                } catch (IllegalArgumentException e) {
                    return badArgument(spec, e.getMessage());
                }
                String newName = name == null ? current.name() : name;
                client.updateProvider(current.id(), new ProviderInstanceRequest(newName, current.type(), config));
                System.out.println("Updated " + newName);
                return 0;
            } catch (IOException | InterruptedException e) {
                return failed("update", e);
            }
        }
    }

    @CommandLine.Command(name = "remove", aliases = {"delete", "rm"}, description = "Remove a provider instance")
    public static class Remove implements Callable<Integer> {

        @CommandLine.ParentCommand
        ProviderCommand parent;

        @CommandLine.Spec
        CommandLine.Model.CommandSpec spec;

        @CommandLine.Parameters(index = "0", paramLabel = "<id-or-name>", description = "Provider instance id or name")
        String idOrName;

        @Override
        public Integer call() {
            try {
                OrchardClient client = parent.client();
                Optional<ProviderInstanceResponse> found = resolve(client, spec, idOrName);
                if (found.isEmpty()) {
                    return 2;
                }
                client.deleteProvider(found.get().id());
                System.out.println("Removed " + idOrName);
                return 0;
            } catch (IOException | InterruptedException e) {
                return failed("remove", e);
            }
        }
    }
}
