package dev.orchard.core;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Helpers that keep credentials embedded in repository URLs out of logs and storage. */
public final class RepoUrls {

    private static final Pattern USERINFO = Pattern.compile(
        "(?i)^(\\s*(?:[a-z][a-z0-9+.-]*::)?(?:https?|ssh)://)([^/?#@]+)@");

    private RepoUrls() {}

    /** Removes any {@code user[:password]@} from an http(s) or ssh URL authority. */
    public static String redact(String url) {
        if (url == null) {
            return null;
        }
        return USERINFO.matcher(url).replaceFirst("$1");
    }

    /** Rejects http(s) or ssh URLs whose userinfo carries a password. */
    public static void requirePasswordFree(String url) {
        if (url == null) {
            return;
        }
        Matcher m = USERINFO.matcher(url);
        if (m.find() && m.group(2).indexOf(':') >= 0) {
            throw new IllegalArgumentException(
                "repository URL must not contain a password; store GITHUB_TOKEN instead");
        }
    }
}
