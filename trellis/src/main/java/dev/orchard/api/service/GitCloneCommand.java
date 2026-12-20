package dev.orchard.api.service;

import dev.orchard.vine.ShellQuote;
import java.nio.charset.StandardCharsets;

/** Builds the {@code git clone} command line and the stdin that carries a clone token. */
final class GitCloneCommand {

    /** Git run without the host user's configuration, credential helpers, hooks or prompts. */
    static final String LOCKED_DOWN_GIT = "env GIT_TERMINAL_PROMPT=0 GIT_CONFIG_GLOBAL=/dev/null "
        + "GIT_CONFIG_NOSYSTEM=1 git -c core.hooksPath=/dev/null -c credential.helper=";

    private static final String LOCKED_DOWN_PREFIX = "env GIT_TERMINAL_PROMPT=0 GIT_CONFIG_GLOBAL=/dev/null "
        + "GIT_CONFIG_NOSYSTEM=1 git -c core.hooksPath=/dev/null";

    /** Reads the token from the variable, so argv carries only the variable's name. */
    private static final String CREDENTIAL_HELPER =
        "!f(){ p=; h=; while IFS= read -r l && [ -n \"$l\" ]; do case \"$l\" in protocol=*) p=${l#protocol=};; host=*) h=${l#host=};; esac; done; "
            + "[ \"$1\" = get ] && [ \"$p\" = https ] && [ \"$h\" = github.com ] || return 1; "
            + "echo username=x-access-token; echo \"password=$ORCHARD_GIT_TOKEN\"; }; f";

    static String credentialHelper() {
        return CREDENTIAL_HELPER;
    }

    private static final String READ_TOKEN = "IFS= read -r ORCHARD_GIT_TOKEN; export ORCHARD_GIT_TOKEN; ";

    private GitCloneCommand() {
    }

    static String command(String git, String branch, String repoUrl, String workspace,
                          boolean container, boolean withToken) {
        String clone = " clone --branch %s --depth 1 -- %s %s".formatted(
            ShellQuote.quote(branch), ShellQuote.quote(repoUrl), ShellQuote.quote(workspace));
        if (!withToken) {
            return (container ? LOCKED_DOWN_GIT : git) + clone;
        }
        String helper = " -c credential.helper=" + ShellQuote.quote(CREDENTIAL_HELPER);
        return READ_TOKEN + (container ? LOCKED_DOWN_PREFIX : git) + helper + clone;
    }

    static byte[] stdin(String token) {
        if (token == null) {
            return null;
        }
        String t = token;
        if (t.endsWith("\r\n")) {
            t = t.substring(0, t.length() - 2);
        } else if (t.endsWith("\n")) {
            t = t.substring(0, t.length() - 1);
        }
        if (t.indexOf('\n') >= 0 || t.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("clone token must not contain a line break");
        }
        return (t + "\n").getBytes(StandardCharsets.UTF_8);
    }
}
