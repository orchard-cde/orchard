package dev.orchard.trowel.command;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.orchard.trowel.Trowel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderCommandTest {

    private static final String AWS_ID = "11111111-1111-1111-1111-111111111111";
    private static final String AWS_PROD_ID = "22222222-2222-2222-2222-222222222222";
    private static final String CREATED_ID = "33333333-3333-3333-3333-333333333333";
    private static final String BASE = "/api/nursery/providers";
    private static final String STAMPS = "\"createdAt\":\"2026-12-01T10:00:00Z\",\"updatedAt\":\"2026-12-01T11:00:00Z\"";
    private static final String STORED = "{\"id\":\"" + AWS_ID + "\",\"type\":\"container\",\"name\":\"aws\","
        + "\"config\":{\"workspaceRoot\":\"/tmp/plots\",\"engineUrl\":null}," + STAMPS + "}";
    private static final String LIST = "[" + STORED + ",{\"id\":\"" + AWS_PROD_ID + "\",\"type\":\"aws-ec2\","
        + "\"name\":\"aws-prod\",\"config\":{}," + STAMPS + "}]";
    private static final String CREATED = "{\"id\":\"" + CREATED_ID + "\",\"type\":\"aws-ec2\",\"name\":\"x\","
        + "\"config\":{}," + STAMPS + "}";
    private static final String BAD_REQUEST =
        "{\"status\":400,\"error\":\"Bad Request\",\"message\":\"container config: unknown property 'bogus'\"}";

    private HttpServer server;
    private final AtomicReference<String> method = new AtomicReference<>();
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> body = new AtomicReference<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private volatile String listBody = LIST;
    private volatile boolean badRequest;
    private ByteArrayOutputStream out;
    private ByteArrayOutputStream err;
    private PrintStream origOut;
    private PrintStream origErr;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(BASE, exchange -> {
            String m = exchange.getRequestMethod();
            String p = exchange.getRequestURI().getPath();
            String b = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(m + " " + p);
            method.set(m);
            path.set(p);
            body.set(b);
            if (badRequest && !m.equals("GET")) {
                respond(exchange, 400, BAD_REQUEST);
            } else if (m.equals("GET") && p.equals(BASE)) {
                respond(exchange, 200, listBody);
            } else if (m.equals("GET")) {
                respond(exchange, 200, STORED);
            } else if (m.equals("POST")) {
                respond(exchange, 201, CREATED);
            } else if (m.equals("PUT")) {
                respond(exchange, 200, STORED);
            } else if (m.equals("DELETE")) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            } else {
                respond(exchange, 405, "{}");
            }
        });
        server.start();
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        origOut = System.out;
        origErr = System.err;
        System.setOut(new PrintStream(out));
        System.setErr(new PrintStream(err));
    }

    @AfterEach
    void tearDown() {
        System.setOut(origOut);
        System.setErr(origErr);
        server.stop(0);
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] resp = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, resp.length);
        exchange.getResponseBody().write(resp);
        exchange.close();
    }

    private int run(String... args) {
        String[] base = {"-s", "http://127.0.0.1:" + server.getAddress().getPort(),
            "--cultivator", UUID.randomUUID().toString(), "provider"};
        String[] all = new String[base.length + args.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(args, 0, all, base.length, args.length);
        return new CommandLine(new Trowel()).execute(all);
    }

    private String stdout() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void list_empty_printsHint() {
        listBody = "[]";

        int exit = run("list");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE);
        assertThat(stdout()).isEqualTo("No provider instances. Use 'provider add' to create one." + System.lineSeparator());
    }

    @Test
    void list_printsIdNameType() {
        int exit = run("ls");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE);
        assertThat(stdout()).isEqualTo(
            AWS_ID + "  aws  container" + System.lineSeparator()
                + AWS_PROD_ID + "  aws-prod  aws-ec2" + System.lineSeparator());
    }

    @Test
    void show_byId_printsConfigJson() {
        int exit = run("show", AWS_ID);

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE + "/" + AWS_ID);
        assertThat(stdout())
            .contains("id: " + AWS_ID)
            .contains("name: aws")
            .contains("type: container")
            .contains("created: 2026-12-01T10:00:00Z")
            .contains("updated: 2026-12-01T11:00:00Z")
            .contains("\"workspaceRoot\" : \"/tmp/plots\"")
            .contains("\"engineUrl\" : null");
    }

    @Test
    void show_byName_exactMatchOnly() {
        int exit = run("show", "aws");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE);
        assertThat(stdout()).contains("id: " + AWS_ID).contains("name: aws");
    }

    @Test
    void show_nonCanonicalUuidLikeName_resolvesByName() {
        String id = "44444444-4444-4444-4444-444444444444";
        listBody = "[{\"id\":\"" + id + "\",\"type\":\"container\",\"name\":\"1-2-3-4-5\","
            + "\"config\":{}," + STAMPS + "}]";

        int exit = run("show", "1-2-3-4-5");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE);
        assertThat(stdout()).contains("id: " + id);
    }

    @Test
    void show_unknownName_exit2_noGet() {
        int exit = run("show", "aw");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).containsExactly("GET " + BASE);
        assertThat(stderr()).contains("no provider instance named 'aw'");
    }

    @Test
    void add_sendsComposedBodyAndPrintsId() {
        int exit = run("add", "--type", "aws-ec2", "--name", "x",
            "--config", "region=us-east-1", "--config", "instanceTypeMapping.2=t3.small");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("POST " + BASE);
        assertThat(body.get()).isEqualTo("{\"name\":\"x\",\"type\":\"aws-ec2\","
            + "\"config\":{\"region\":\"us-east-1\",\"instanceTypeMapping\":{\"2\":\"t3.small\"}}}");
        assertThat(stdout()).isEqualTo("Created provider instance " + CREATED_ID + System.lineSeparator());
    }

    @Test
    void add_configFileThenPairs(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("c.json");
        Files.writeString(file, "{\"region\":\"eu-west-1\",\"subnetId\":\"subnet-1\"}");

        int exit = run("add", "--type", "aws-ec2", "--name", "x",
            "--config-file", file.toString(), "--config", "region=us-east-1");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("POST " + BASE);
        assertThat(body.get()).isEqualTo("{\"name\":\"x\",\"type\":\"aws-ec2\","
            + "\"config\":{\"region\":\"us-east-1\",\"subnetId\":\"subnet-1\"}}");
    }

    @Test
    void edit_fetchesThenPutsOverlay() {
        int exit = run("edit", "aws", "--config", "workspaceRoot=/srv/plots");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly(
            "GET " + BASE, "PUT " + BASE + "/" + AWS_ID);
        assertThat(body.get())
            .contains("\"engineUrl\":null")
            .isEqualTo("{\"name\":\"aws\",\"type\":\"container\","
                + "\"config\":{\"workspaceRoot\":\"/srv/plots\",\"engineUrl\":null}}");
        assertThat(stdout()).isEqualTo("Updated aws" + System.lineSeparator());
    }

    @Test
    void edit_configFileThenPairs_replacesStored(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("c.json");
        Files.writeString(file, "{\"engineUrl\":\"unix:///run/podman.sock\"}");

        int exit = run("edit", AWS_ID, "--name", "local",
            "--config-file", file.toString(), "--config", "network=orchard");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE + "/" + AWS_ID, "PUT " + BASE + "/" + AWS_ID);
        assertThat(body.get())
            .doesNotContain("workspaceRoot")
            .isEqualTo("{\"name\":\"local\",\"type\":\"container\","
                + "\"config\":{\"engineUrl\":\"unix:///run/podman.sock\",\"network\":\"orchard\"}}");
        assertThat(stdout()).isEqualTo("Updated local" + System.lineSeparator());
    }

    @Test
    void remove_byName_deletesRightId() {
        int exit = run("rm", "aws-prod");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE, "DELETE " + BASE + "/" + AWS_PROD_ID);
        assertThat(stdout()).isEqualTo("Removed aws-prod" + System.lineSeparator());
    }

    @Test
    void serverBadRequest_printsBodyExit1() {
        badRequest = true;

        int exit = run("add", "--type", "container", "--name", "x", "--config", "bogus=1");

        assertThat(exit).isEqualTo(1);
        assertThat(requests).containsExactly("POST " + BASE);
        assertThat(body.get()).contains("\"bogus\":\"1\"");
        assertThat(stderr())
            .startsWith("Failed to create provider instance: Server returned 400: ")
            .contains("container config: unknown property 'bogus'");
    }

    @Test
    void add_badPair_exit2_noRequest() {
        int exit = run("add", "--type", "aws-ec2", "--name", "x", "--config", "region");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).contains("expected KEY=VALUE, got 'region'");
    }
}
