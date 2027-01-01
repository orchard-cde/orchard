package org.orchard.trowel;

import org.orchard.trowel.auth.AuthProvider;
import org.orchard.trowel.auth.NoAuthProvider;
import org.orchard.trowel.auth.TokenAuthProvider;
import org.orchard.trowel.command.BeeCommand;
import org.orchard.trowel.command.ConfigCommand;
import org.orchard.trowel.command.DevServerCommand;
import org.orchard.trowel.command.GroveCommand;
import org.orchard.trowel.command.LoginCommand;
import org.orchard.trowel.command.ProviderCommand;
import org.orchard.trowel.command.SecretCommand;
import org.orchard.trowel.command.SshKeyCommand;
import org.orchard.trowel.command.StatusCommand;
import org.orchard.trowel.config.ConfigException;
import org.orchard.trowel.config.ConfigLoader;
import org.orchard.trowel.config.OrchardConfig;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.util.concurrent.Callable;

@Command(
    name = "trowel",
    mixinStandardHelpOptions = true,
    versionProvider = TrowelVersionProvider.class,
    description = "Cultivate your cloud development environments",
    subcommands = {
        GroveCommand.class,
        BeeCommand.class,
        ConfigCommand.class,
        StatusCommand.class,
        DevServerCommand.class,
        SshKeyCommand.class,
        SecretCommand.class,
        ProviderCommand.class,
        LoginCommand.class,
        CommandLine.HelpCommand.class
    },
    header = {
        "",
        "@|green  _____ ____   _____        _______ _     |@",
        "@|green |_   _|  _ \\ / _ \\ \\      / / ____| |    |@",
        "@|green   | | | |_) | | | \\ \\ /\\ / /|  _| | |    |@",
        "@|green   | | |  _ <| |_| |\\ V  V / | |___| |___ |@",
        "@|green   |_| |_| \\_\\\\___/  \\_/\\_/  |_____|_____|@",
        "",
        "@|yellow        The Orchard Planting Tool|@",
        ""
    }
)
public class Trowel implements Callable<Integer> {

    public static final String CLIENT_ID = "trowel-cli";

    @Option(names = {"-s", "--server"}, description = "Orchard server URL")
    private String serverUrl;

    @Option(names = {"-t", "--target"}, description = "Named config target to use (overrides active target in config)")
    private String targetName;

    public static void main(String[] args) {
        int exitCode = createCommandLine().execute(args);
        System.exit(exitCode);
    }

    /**
     * Builds the configured CommandLine used by both the CLI entry point and
     * tests. A {@link ConfigException} (e.g. an unknown {@code --target}) is
     * turned into a stderr message and exit code 1 here, rather than calling
     * {@code System.exit} from deep inside a value getter.
     */
    public static CommandLine createCommandLine() {
        return new CommandLine(new Trowel())
            .setColorScheme(createColorScheme())
            .setExecutionExceptionHandler((ex, cmd, parseResult) -> {
                if (ex instanceof ConfigException) {
                    System.err.println(ex.getMessage());
                    return 1;
                }
                throw ex;
            });
    }

    @Override
    public Integer call() {
        CommandLine.usage(this, System.out);
        return 0;
    }

    public String getServerUrl() {
        if (serverUrl != null) {
            return serverUrl;
        }
        String env = System.getenv("ORCHARD_SERVER_URL");
        if (env != null) {
            return env;
        }
        OrchardConfig.Target target = resolveConfigTarget();
        if (target != null && target.server() != null) {
            return target.server();
        }
        return "http://localhost:17778";
    }

    public AuthProvider getAuthProvider() {
        OrchardConfig.Target target = resolveConfigTarget();
        if (target != null && target.accessToken() != null && target.refreshToken() != null
                && target.fenceServer() != null && target.expiresAt() != null) {
            return new TokenAuthProvider(
                target.accessToken(),
                target.refreshToken(),
                target.expiresAt(),
                target.fenceServer(),
                CLIENT_ID
            );
        }
        return new NoAuthProvider();
    }

    public String getSshKeyName() {
        OrchardConfig.Target target = resolveConfigTarget();
        return target != null ? target.sshKey() : null;
    }

    /** Returns the --target flag value or ORCHARD_TARGET env var, or null if neither is set. */
    public String getTargetName() {
        if (targetName != null) {
            return targetName;
        }
        return System.getenv("ORCHARD_TARGET");
    }

    public OrchardConfig.Target resolveConfigTarget() {
        OrchardConfig config = ConfigLoader.load();
        if (config == null || config.targets() == null) {
            return null;
        }
        String explicitName = getTargetName();
        String name = explicitName != null ? explicitName : config.active();
        if (name == null) {
            return null;
        }
        OrchardConfig.Target target = config.targets().get(name);
        if (target == null && explicitName != null) {
            throw new ConfigException("Error: target '" + explicitName + "' not found in config. Available: " + config.targets().keySet());
        }
        return target;
    }

    private static CommandLine.Help.ColorScheme createColorScheme() {
        return new CommandLine.Help.ColorScheme.Builder()
            .commands(CommandLine.Help.Ansi.Style.bold, CommandLine.Help.Ansi.Style.fg_green)
            .options(CommandLine.Help.Ansi.Style.fg_yellow)
            .parameters(CommandLine.Help.Ansi.Style.fg_cyan)
            .optionParams(CommandLine.Help.Ansi.Style.italic)
            .build();
    }
}
