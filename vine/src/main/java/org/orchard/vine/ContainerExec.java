package org.orchard.vine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;

/**
 * Immutable builder for the argv of an exec into a fruit: {@code <cli> exec} into a container, or
 * {@link #ENTER} in a pod that is itself the fruit. Flags come out in a fixed order. For an engine:
 * {@code -d}, {@code -i}, {@code -t}, {@code -e}, {@code -u}, {@code -w}, then the container id and
 * the shell. In a pod: {@code -u}, {@code -w}, {@code -e}, then the shell.
 */
public final class ContainerExec {

    /** The entry script of a pod grove, which switches to the fruit's user and environment. */
    public static final String ENTER = "/.orchard/enter";

    private final String cli;
    private final String containerId;
    private final boolean detached;
    private final boolean stdin;
    private final boolean tty;
    private final SequencedMap<String, String> env;
    private final String user;
    private final String workdir;

    private ContainerExec(String cli, String containerId, boolean detached, boolean stdin, boolean tty,
                          SequencedMap<String, String> env, String user, String workdir) {
        this.cli = cli;
        this.containerId = containerId;
        this.detached = detached;
        this.stdin = stdin;
        this.tty = tty;
        this.env = env;
        this.user = user;
        this.workdir = workdir;
    }

    public static ContainerExec of(String cli, String containerId) {
        return new ContainerExec(cli, containerId, false, false, false, new LinkedHashMap<>(), null, null);
    }

    /** An exec on a command channel that is already inside the grove pod. */
    public static ContainerExec inPod() {
        return of(null, null);
    }

    /** Runs as {@code user}; {@code null} means no {@code -u}. */
    public ContainerExec user(String user) {
        return new ContainerExec(cli, containerId, detached, stdin, tty, env, user, workdir);
    }

    /** Starts in {@code workdir}; {@code null} means no {@code -w}. */
    public ContainerExec workdir(String workdir) {
        return new ContainerExec(cli, containerId, detached, stdin, tty, env, user, workdir);
    }

    public ContainerExec env(String key, String value) {
        SequencedMap<String, String> next = new LinkedHashMap<>(env);
        next.put(key, value);
        return new ContainerExec(cli, containerId, detached, stdin, tty, next, user, workdir);
    }

    /** {@code -d} when {@code detached} (engine only; a pod's enter script has no detach mode). */
    public ContainerExec detach(boolean detached) {
        return new ContainerExec(cli, containerId, detached, stdin, tty, env, user, workdir);
    }

    /** {@code -i} when {@code stdin}, {@code -t} when {@code tty}; neither in a pod. */
    public ContainerExec interactive(boolean stdin, boolean tty) {
        return new ContainerExec(cli, containerId, detached, stdin, tty, env, user, workdir);
    }

    /** Runs {@code command} with {@code /bin/sh -c}. */
    public Terminal shell(String command) {
        return new Terminal(List.of("/bin/sh", "-c", command));
    }

    /** Starts a login shell: {@code /bin/sh -il} when {@code interactiveFlag}, else {@code /bin/sh -l}. */
    public Terminal loginShell(boolean interactiveFlag) {
        return new Terminal(List.of("/bin/sh", interactiveFlag ? "-il" : "-l"));
    }

    /** A finished exec whose argv is fixed. */
    public final class Terminal {

        private final List<String> shell;

        private Terminal(List<String> shell) {
            this.shell = shell;
        }

        public List<String> argv() {
            List<String> argv = cli == null ? enterArgv() : engineArgv();
            argv.addAll(shell);
            return List.copyOf(argv);
        }

        private List<String> enterArgv() {
            List<String> argv = new ArrayList<>(List.of(ENTER));
            addUserAndWorkdir(argv);
            addEnv(argv);
            return argv;
        }

        private List<String> engineArgv() {
            List<String> argv = new ArrayList<>(List.of(cli, "exec"));
            if (detached) {
                argv.add("-d");
            }
            if (stdin) {
                argv.add("-i");
            }
            if (tty) {
                argv.add("-t");
            }
            addEnv(argv);
            addUserAndWorkdir(argv);
            argv.add(containerId);
            return argv;
        }

        private void addEnv(List<String> argv) {
            for (Map.Entry<String, String> e : env.entrySet()) {
                argv.addAll(List.of("-e", e.getKey() + "=" + e.getValue()));
            }
        }

        private void addUserAndWorkdir(List<String> argv) {
            if (user != null) {
                argv.addAll(List.of("-u", user));
            }
            if (workdir != null) {
                argv.addAll(List.of("-w", workdir));
            }
        }

        /** {@link #argv()} quoted into one shell command line. */
        public String commandLine() {
            return ShellQuote.join(argv());
        }
    }
}
