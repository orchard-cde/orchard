package dev.orchard.trowel.command;

import dev.orchard.trowel.Trowel;
import dev.orchard.trowel.client.OrchardClient;
import dev.orchard.trowel.client.OrchardClient.ProviderInstanceRequest;
import dev.orchard.trowel.client.OrchardClient.ProviderInstanceResponse;
import picocli.CommandLine;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
        ProviderCommand.Remove.class,
        ProviderCommand.Default.class
    }
)
public class ProviderCommand implements Callable<Integer> {

    private static final JsonMapper JSON = JsonMapper.builder().build();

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
        Optional<ProviderInstanceResponse> named = client.listProviders().stream()
            .filter(p -> p.name().equals(idOrName))
            .findFirst();
        if (named.isPresent()) {
            return named;
        }
        UUID id;
        try {
            id = UUID.fromString(idOrName);
        } catch (IllegalArgumentException e) {
            badArgument(spec, "no provider instance named '" + idOrName + "'");
            return Optional.empty();
        }
        return Optional.of(client.getProvider(id));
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
                    System.out.println((p.isDefault() ? "* " : "  ") + p.id() + "  " + p.name() + "  " + p.type());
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

        @CommandLine.Mixin
        InstanceRef target;

        @Override
        public Integer call() {
            try {
                Optional<ProviderInstanceResponse> found = resolve(parent.client(), spec, target.idOrName);
                if (found.isEmpty()) {
                    return 2;
                }
                ProviderInstanceResponse p = found.get();
                System.out.println("id: " + p.id());
                System.out.println("name: " + p.name());
                System.out.println("type: " + p.type());
                System.out.println("default: " + p.isDefault());
                System.out.println("created: " + p.createdAt());
                System.out.println("updated: " + p.updatedAt());
                System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(p.config()));
                return 0;
            } catch (IOException | InterruptedException e) {
                return failed("show", e);
            }
        }
    }

    static class InstanceRef {

        @CommandLine.Parameters(index = "0", paramLabel = "<id-or-name>", description = "Provider instance id or name")
        String idOrName;
    }

    static class AddArgs {

        @CommandLine.Option(names = "--name", required = true, description = "Unique instance name")
        String name;
    }

    static class EditArgs {

        @CommandLine.Mixin
        InstanceRef target;

        @CommandLine.Option(names = "--name", description = "New instance name")
        String name;

        @CommandLine.Option(names = "--clear-machine-types", description = "Set machineTypeMapping to null (the defaults)")
        boolean clearMachineTypes;

        /** The fields to set to null: {@code flags} says, for each nullable field, whether its flag was given. */
        Set<String> cleared(Map<String, Boolean> flags) {
            Set<String> cleared = new HashSet<>();
            if (clearMachineTypes) {
                cleared.add("machineTypeMapping");
            }
            flags.forEach((field, clear) -> {
                if (clear) {
                    cleared.add(field);
                }
            });
            return cleared;
        }
    }

    @CommandLine.Command(name = "add", description = "Create a provider instance of the given type")
    public static class Add {

        @CommandLine.ParentCommand
        ProviderCommand parent;

        @CommandLine.Command(name = "qemu-local", description = "Create a qemu-local instance")
        int qemuLocal(@CommandLine.Mixin(name = "options") ProviderOptions.QemuLocal options,
                      @CommandLine.Mixin AddArgs args) {
            return create(options, args.name);
        }

        @CommandLine.Command(name = "aws-ec2", description = "Create an aws-ec2 instance")
        int awsEc2(@CommandLine.Mixin(name = "options") ProviderOptions.AwsEc2 options,
                   @CommandLine.Mixin AddArgs args) {
            return create(options, args.name);
        }

        @CommandLine.Command(name = "azure-vm", description = "Create an azure-vm instance")
        int azureVm(@CommandLine.Mixin(name = "options") ProviderOptions.AzureVm options,
                    @CommandLine.Mixin AddArgs args) {
            return create(options, args.name);
        }

        @CommandLine.Command(name = "gcp-compute", description = "Create a gcp-compute instance")
        int gcpCompute(@CommandLine.Mixin(name = "options") ProviderOptions.GcpCompute options,
                       @CommandLine.Mixin AddArgs args) {
            return create(options, args.name);
        }

        @CommandLine.Command(name = "container", description = "Create a container instance")
        int container(@CommandLine.Mixin(name = "options") ProviderOptions.Container options,
                      @CommandLine.Mixin AddArgs args) {
            return create(options, args.name);
        }

        @CommandLine.Command(name = "kubernetes", description = "Create a kubernetes instance")
        int kubernetes(@CommandLine.Mixin(name = "options") ProviderOptions.Kubernetes options,
                       @CommandLine.Mixin AddArgs args) {
            return create(options, args.name);
        }

        private int create(ProviderOptions options, String name) {
            Map<String, Object> config;
            try {
                config = options.toConfig();
            } catch (IllegalArgumentException e) {
                return badArgument(options.spec, e.getMessage());
            }
            try {
                ProviderInstanceResponse created =
                    parent.client().createProvider(new ProviderInstanceRequest(name, options.type(), config));
                System.out.println("Created provider instance " + created.id());
                return 0;
            } catch (IOException | InterruptedException e) {
                return failed("create", e);
            }
        }
    }

    @CommandLine.Command(name = "edit", description = "Rename a provider instance or change the options given")
    public static class Edit {

        @CommandLine.ParentCommand
        ProviderCommand parent;

        @CommandLine.Command(name = "qemu-local", description = "Edit a qemu-local instance")
        int qemuLocal(@CommandLine.Mixin(name = "options") ProviderOptions.QemuLocal options,
                      @CommandLine.Mixin EditArgs args,
                      @CommandLine.Option(names = "--clear-ssh-key-path", description = "Set sshKeyPath to null") boolean clearSshKeyPath,
                      @CommandLine.Mixin WoodshedClearFlags woodshed) {
            Map<String, Boolean> flags = woodshed.flags();
            flags.put("sshKeyPath", clearSshKeyPath);
            return update(options, args, args.cleared(flags));
        }

        @CommandLine.Command(name = "aws-ec2", description = "Edit an aws-ec2 instance")
        int awsEc2(@CommandLine.Mixin(name = "options") ProviderOptions.AwsEc2 options,
                   @CommandLine.Mixin EditArgs args,
                   @CommandLine.Option(names = "--clear-ssh-key-path", description = "Set sshKeyPath to null") boolean clearSshKeyPath,
                   @CommandLine.Mixin WoodshedClearFlags woodshed) {
            Map<String, Boolean> flags = woodshed.flags();
            flags.put("sshKeyPath", clearSshKeyPath);
            return update(options, args, args.cleared(flags));
        }

        @CommandLine.Command(name = "azure-vm", description = "Edit an azure-vm instance")
        int azureVm(@CommandLine.Mixin(name = "options") ProviderOptions.AzureVm options,
                    @CommandLine.Mixin EditArgs args) {
            return update(options, args, args.cleared(Map.of()));
        }

        @CommandLine.Command(name = "gcp-compute", description = "Edit a gcp-compute instance")
        int gcpCompute(@CommandLine.Mixin(name = "options") ProviderOptions.GcpCompute options,
                       @CommandLine.Mixin EditArgs args) {
            return update(options, args, args.cleared(Map.of()));
        }

        @CommandLine.Command(name = "container", description = "Edit a container instance")
        int container(@CommandLine.Mixin(name = "options") ProviderOptions.Container options,
                      @CommandLine.Mixin EditArgs args,
                      @CommandLine.Option(names = "--clear-engine-url", description = "Set engineUrl to null") boolean clearEngineUrl) {
            return update(options, args, args.cleared(Map.of("engineUrl", clearEngineUrl)));
        }

        @CommandLine.Command(name = "kubernetes", description = "Edit a kubernetes instance")
        int kubernetes(@CommandLine.Mixin(name = "options") ProviderOptions.Kubernetes options,
                       @CommandLine.Mixin EditArgs args,
                       @CommandLine.Mixin KubernetesClearFlags flags,
                       @CommandLine.Mixin WoodshedClearFlags woodshed) {
            Map<String, Boolean> cleared = woodshed.flags();
            cleared.putAll(Map.ofEntries(
                    Map.entry("storageClass", flags.storageClass),
                    Map.entry("builderImage", flags.builderImage),
                    Map.entry("buildkitImage", flags.buildkitImage),
                    Map.entry("pauseImage", flags.pauseImage),
                    Map.entry("kubeconfig", flags.kubeconfig),
                    Map.entry("readyTimeoutSeconds", flags.readyTimeoutSeconds),
                    Map.entry("setupTimeoutSeconds", flags.setupTimeoutSeconds),
                    Map.entry("buildTimeoutSeconds", flags.buildTimeoutSeconds),
                    Map.entry("deleteTimeoutSeconds", flags.deleteTimeoutSeconds),
                    Map.entry("closeDrainTimeoutSeconds", flags.closeDrainTimeoutSeconds),
                    Map.entry("apiRetries", flags.apiRetries),
                    Map.entry("apiRetryDelayMillis", flags.apiRetryDelayMillis),
                    Map.entry("apiRetryTimeoutSeconds", flags.apiRetryTimeoutSeconds)));
            return update(options, args, args.cleared(cleared));
        }

        static final class WoodshedClearFlags {

            @CommandLine.Option(names = "--clear-woodshed-url",
                description = "Set woodshedUrl to null, so the server's orchard.woodshed.url applies (off if unset)")
            boolean url;

            @CommandLine.Option(names = "--clear-woodshed-registries",
                description = "Set woodshedRegistries to null, so the server's setting or the built-in list applies")
            boolean registries;

            Map<String, Boolean> flags() {
                return new HashMap<>(Map.of("woodshedUrl", url, "woodshedRegistries", registries));
            }
        }

        static final class KubernetesClearFlags {

            @CommandLine.Option(names = "--clear-builder-image", description = "Set builderImage to null")
            boolean builderImage;

            @CommandLine.Option(names = "--clear-buildkit-image", description = "Set buildkitImage to null")
            boolean buildkitImage;

            @CommandLine.Option(names = "--clear-pause-image", description = "Set pauseImage to null")
            boolean pauseImage;

            @CommandLine.Option(names = "--clear-storage-class", description = "Set storageClass to null")
            boolean storageClass;

            @CommandLine.Option(names = "--clear-kubeconfig", description = "Set kubeconfig to null")
            boolean kubeconfig;

            @CommandLine.Option(names = "--clear-ready-timeout-seconds",
                description = "Set readyTimeoutSeconds to null")
            boolean readyTimeoutSeconds;

            @CommandLine.Option(names = "--clear-setup-timeout-seconds",
                description = "Set setupTimeoutSeconds to null")
            boolean setupTimeoutSeconds;

            @CommandLine.Option(names = "--clear-build-timeout-seconds",
                description = "Set buildTimeoutSeconds to null")
            boolean buildTimeoutSeconds;

            @CommandLine.Option(names = "--clear-delete-timeout-seconds",
                description = "Set deleteTimeoutSeconds to null")
            boolean deleteTimeoutSeconds;

            @CommandLine.Option(names = "--clear-close-drain-timeout-seconds",
                description = "Set closeDrainTimeoutSeconds to null")
            boolean closeDrainTimeoutSeconds;

            @CommandLine.Option(names = "--clear-api-retries", description = "Set apiRetries to null")
            boolean apiRetries;

            @CommandLine.Option(names = "--clear-api-retry-delay-millis",
                description = "Set apiRetryDelayMillis to null")
            boolean apiRetryDelayMillis;

            @CommandLine.Option(names = "--clear-api-retry-timeout-seconds",
                description = "Set apiRetryTimeoutSeconds to null")
            boolean apiRetryTimeoutSeconds;
        }

        private int update(ProviderOptions options, EditArgs args, Set<String> cleared) {
            Map<String, Object> changes;
            try {
                changes = options.changes(cleared);
            } catch (IllegalArgumentException e) {
                return badArgument(options.spec, e.getMessage());
            }
            try {
                OrchardClient client = parent.client();
                Optional<ProviderInstanceResponse> found = resolve(client, options.spec, args.target.idOrName);
                if (found.isEmpty()) {
                    return 2;
                }
                ProviderInstanceResponse current = found.get();
                if (!current.type().equals(options.type())) {
                    return badArgument(options.spec, current.name() + " is a " + current.type()
                        + " instance; use 'provider edit " + current.type() + "'");
                }
                String newName = args.name == null ? current.name() : args.name;
                client.updateProvider(current.id(), new ProviderInstanceRequest(
                    newName, current.type(), ProviderOptions.overlay(current.config(), changes)));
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

        @CommandLine.Mixin
        InstanceRef target;

        @Override
        public Integer call() {
            try {
                OrchardClient client = parent.client();
                Optional<ProviderInstanceResponse> found = resolve(client, spec, target.idOrName);
                if (found.isEmpty()) {
                    return 2;
                }
                client.deleteProvider(found.get().id());
                System.out.println("Removed " + target.idOrName);
                return 0;
            } catch (IOException | InterruptedException e) {
                return failed("remove", e);
            }
        }
    }

    @CommandLine.Command(name = "default", description = "Make a provider instance the default for new groves")
    public static class Default implements Callable<Integer> {

        @CommandLine.ParentCommand
        ProviderCommand parent;

        @CommandLine.Spec
        CommandLine.Model.CommandSpec spec;

        @CommandLine.Mixin
        InstanceRef target;

        @Override
        public Integer call() {
            try {
                OrchardClient client = parent.client();
                Optional<ProviderInstanceResponse> found = resolve(client, spec, target.idOrName);
                if (found.isEmpty()) {
                    return 2;
                }
                ProviderInstanceResponse updated = client.setDefaultProvider(found.get().id());
                System.out.println("Default provider instance: " + updated.name());
                return 0;
            } catch (IOException | InterruptedException e) {
                return failed("set the default of", e);
            }
        }
    }
}
