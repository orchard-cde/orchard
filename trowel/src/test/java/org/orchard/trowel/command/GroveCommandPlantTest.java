package org.orchard.trowel.command;

import com.sun.net.httpserver.HttpServer;
import org.orchard.trowel.Trowel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class GroveCommandPlantTest {

    private static final String GROVE =
        "{\"id\":\"11111111-1111-1111-1111-111111111111\",\"name\":\"g\",\"state\":\"PLANTING\"}";

    @TempDir
    Path tempDir;

    private String originalHome;

    private HttpServer server;
    private final AtomicReference<String> body = new AtomicReference<>();
    private PrintStream origOut;
    private PrintStream origErr;

    @BeforeEach
    void setUp() throws Exception {
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/groves", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = GROVE.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(201, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        origOut = System.out;
        origErr = System.err;
        System.setOut(new PrintStream(new ByteArrayOutputStream()));
        System.setErr(new PrintStream(new ByteArrayOutputStream()));
    }

    @AfterEach
    void tearDown() {
        System.setProperty("user.home", originalHome);
        System.setOut(origOut);
        System.setErr(origErr);
        server.stop(0);
    }

    private int plant(String... extra) {
        String[] base = {"-s", "http://127.0.0.1:" + server.getAddress().getPort(),
            "grove", "plant", "https://github.com/test/repo"};
        String[] all = new String[base.length + extra.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(extra, 0, all, base.length, extra.length);
        return new CommandLine(new Trowel()).execute(all);
    }

    @Test
    void plant_passesProviderToTheClient() {
        assertThat(plant("--provider", "lab")).isZero();
        assertThat(body.get()).contains("\"provider\":\"lab\"");

        assertThat(plant("-p", "lab2")).isZero();
        assertThat(body.get()).contains("\"provider\":\"lab2\"");
    }

    @Test
    void plant_withoutProvider_sendsNull() {
        assertThat(plant()).isZero();

        assertThat(body.get()).contains("\"provider\":null");
    }
}
