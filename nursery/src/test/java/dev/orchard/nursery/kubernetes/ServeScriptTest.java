package dev.orchard.nursery.kubernetes;

import dev.orchard.nursery.kubernetes.ScriptContainers.Result;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code serve.sh} with a real Node.js. */
class ServeScriptTest {

    private static final String NODE = "docker.io/library/node:22-bookworm-slim";

    private static final String REQUEST = """
        fetch("http://127.0.0.1:8080/image.tar", {headers: {authorization: "Bearer " + process.argv[1]}})
            .then(async response => console.log(response.status, await response.text()))
        """;

    private static String server(ScriptContainers engine) throws Exception {
        String container = engine.start(NODE);
        engine.install(container, "serve.sh", "/serve.sh");
        engine.sh(container, "mkdir /out && printf image >/out/image.tar && : >/out/workspace.tar");
        return container;
    }

    @Test
    void servesTheBearerOfTheToken() throws Exception {
        try (ScriptContainers engine = new ScriptContainers()) {
            String container = server(engine);

            Result served = engine.exec(container, "sekret", "sh", "/serve.sh", "/out");

            assertThat(served.status()).as(served.err()).isZero();
            assertThat(engine.exec(container, null, "node", "-e", REQUEST, "sekret").out()).isEqualTo("200 image\n");
            assertThat(engine.exec(container, null, "node", "-e", REQUEST, "other").out()).isEqualTo("401 \n");
        }
    }

    @Test
    void failsWhenSomethingElseHoldsThePort() throws Exception {
        try (ScriptContainers engine = new ScriptContainers()) {
            String container = server(engine);
            engine.sh(container, """
                node -e 'require("http").createServer((q, r) => r.end()).listen(8080, "127.0.0.1", () =>
                    require("fs").writeFileSync("/tmp/squatting", ""))' >/dev/null 2>&1 &
                until [ -e /tmp/squatting ]; do sleep 0.1; done
                """);

            Result served = engine.exec(container, "sekret", "sh", "/serve.sh", "/out");

            assertThat(served.status()).isNotZero();
            assertThat(served.err()).contains("EADDRINUSE");
        }
    }
}
