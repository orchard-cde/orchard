package dev.orchard.trowel.config;

import java.util.LinkedHashMap;
import java.util.Map;

public record OrchardConfig(String active, Map<String, Target> targets) {

    public record Target(
        String server,
        String cultivator,
        String fenceServer,
        String accessToken,
        String refreshToken,
        Long expiresAt,
        String sshKey
    ) {
        public Target(String server, String cultivator) {
            this(server, cultivator, null, null, null, null, null);
        }
    }

    public Target activeTarget() {
        if (targets == null || active == null) {
            return null;
        }
        return targets.get(active);
    }

    public static OrchardConfig withDefault() {
        var targets = new LinkedHashMap<String, Target>();
        targets.put("local", new Target("http://localhost:17778", null));
        return new OrchardConfig("local", targets);
    }
}
