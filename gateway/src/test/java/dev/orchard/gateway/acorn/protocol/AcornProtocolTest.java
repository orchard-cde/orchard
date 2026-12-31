package dev.orchard.gateway.acorn.protocol;

import dev.orchard.gateway.acorn.protocol.Messages.Exit;
import dev.orchard.gateway.acorn.protocol.Messages.Hello;
import dev.orchard.gateway.acorn.protocol.Messages.HelloOk;
import dev.orchard.gateway.acorn.protocol.Messages.Message;
import dev.orchard.gateway.acorn.protocol.Messages.OpenErr;
import dev.orchard.gateway.acorn.protocol.Messages.OpenExec;
import dev.orchard.gateway.acorn.protocol.Messages.OpenSftp;
import dev.orchard.gateway.acorn.protocol.Messages.OpenShell;
import dev.orchard.gateway.acorn.protocol.Messages.OpenTcp;
import dev.orchard.gateway.acorn.protocol.Messages.SessionError;
import dev.orchard.gateway.acorn.protocol.Messages.Signal;
import dev.orchard.gateway.acorn.protocol.Messages.StreamErr;
import dev.orchard.gateway.acorn.protocol.Messages.Winch;
import dev.orchard.gateway.acorn.protocol.Messages.Window;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AcornProtocolTest {
    private static final Path TESTDATA = Path.of("../acorn/protocol/testdata");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    void frameGoldenVectors() throws Exception {
        JsonNode golden = MAPPER.readTree(Files.readString(TESTDATA.resolve("frames_v1.golden.json")));
        for (JsonNode vector : golden.get("vectors")) {
            String name = vector.get("name").asString();
            byte[] wire = hex(vector.get("full_wire_hex").asString());
            if (vector.get("valid").asBoolean()) {
                Frame frame = Frame.read(new ByteArrayInputStream(wire));
                assertThat(frame.type().code()).as(name + " type").isEqualTo(vector.get("header").get("type_code").asInt());
                assertThat(frame.streamId()).as(name + " streamId").isEqualTo(vector.get("header").get("stream_id").asInt());
                assertThat(frame.flags()).as(name + " flags").isEqualTo(vector.get("header").get("flags").asInt());
                assertThat(frame.payload()).as(name + " payload").isEqualTo(hex(vector.get("payload_hex").asString()));
                assertThat(frame.encoded()).as(name + " re-encode").isEqualTo(wire);
                assertThat(Frame.decode(wire)).as(name + " strict decode").isEqualTo(frame);
            } else {
                assertThatThrownBy(() -> Frame.decode(wire))
                        .as(name)
                        .isInstanceOf(ProtocolException.class)
                        .satisfies(e -> assertThat(((ProtocolException) e).reason()).isEqualTo(vector.get("error").asString()));
            }
        }
    }

    @Test
    void frameReadSequentialStream() throws Exception {
        Frame first = new Frame(FrameType.OPEN_SHELL, 1, "open".getBytes());
        Frame second = new Frame(FrameType.CLOSE, 1, new byte[0]);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        first.write(out);
        second.write(out);
        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        assertThat(Frame.read(in)).isEqualTo(first);
        assertThat(Frame.read(in)).isEqualTo(second);
        assertThatThrownBy(() -> Frame.read(in)).isInstanceOf(IOException.class);
    }

    @Test
    void messageGoldenVectors() throws Exception {
        JsonNode golden = MAPPER.readTree(Files.readString(TESTDATA.resolve("messages_v1.golden.json")));
        assertThat(golden.get("format").asString()).isEqualTo("acorn-messages-v1");
        assertThat(golden.get("error_codes").get("UNSUPPORTED_VERSION").asInt()).isEqualTo(Messages.CODE_UNSUPPORTED_VERSION);
        assertThat(golden.get("error_codes").get("PROTOCOL").asInt()).isEqualTo(Messages.CODE_PROTOCOL);
        assertThat(golden.get("error_codes").get("UNSUPPORTED").asInt()).isEqualTo(Messages.CODE_UNSUPPORTED);

        int validCount = 0;
        for (JsonNode vector : golden.get("vectors")) {
            String name = vector.get("name").asString();
            FrameType type = FrameType.fromCode(vector.get("type_code").asInt());
            assertThat(type.name()).as(name + " name").isEqualTo(vector.get("type").asString());
            byte[] payload = hex(vector.get("payload_hex").asString());
            if (vector.get("valid").asBoolean()) {
                validCount++;
                Message message = Messages.decode(type, payload);
                assertThat(message.encode()).as(name + " re-encode").isEqualTo(payload);
                assertFields(name, message, vector.get("fields"));
            } else {
                assertThatThrownBy(() -> Messages.decode(type, payload))
                        .as(name)
                        .isInstanceOf(ProtocolException.class)
                        .satisfies(e -> assertThat(((ProtocolException) e).reason()).isEqualTo(vector.get("error").asString()));
            }
        }
        assertThat(validCount).isGreaterThan(10);
    }

    private static void assertFields(String name, Message message, JsonNode fields) {
        switch (message) {
            case Hello m -> {
                assertThat(m.version()).as(name).isEqualTo(fields.get("version").asLong());
                assertThat(m.gatewayBuild()).as(name).isEqualTo(fields.get("gateway_build").asString());
            }
            case HelloOk m -> {
                assertThat(m.version()).as(name).isEqualTo(fields.get("version").asLong());
                assertThat(m.agentVersion()).as(name).isEqualTo(fields.get("agent_version").asString());
                assertThat(m.os()).as(name).isEqualTo(fields.get("os").asString());
                assertThat(m.arch()).as(name).isEqualTo(fields.get("arch").asString());
                assertThat(m.capabilities()).as(name).isEqualTo(fields.get("capabilities").asLong());
            }
            case SessionError m -> assertCodeAndMessage(name, m.code(), m.message(), fields);
            case OpenErr m -> assertCodeAndMessage(name, m.code(), m.message(), fields);
            case StreamErr m -> assertCodeAndMessage(name, m.code(), m.message(), fields);
            case OpenShell m -> {
                assertThat(m.cols()).as(name).isEqualTo(fields.get("cols").asLong());
                assertThat(m.rows()).as(name).isEqualTo(fields.get("rows").asLong());
                assertThat(m.term()).as(name).isEqualTo(fields.get("term").asString());
                assertThat(m.cwd()).as(name).isEqualTo(fields.get("cwd").asString());
                assertThat(m.userHint()).as(name).isEqualTo(fields.get("user_hint").asString());
                assertThat(m.ptyModes()).as(name).isEqualTo(hex(fields.get("pty_modes_hex").asString()));
                assertThat(m.command()).as(name).isEqualTo(fields.get("command").asString());
                assertThat(m.env()).as(name).isEqualTo(jsonMap(fields.get("env")));
            }
            case OpenExec m -> {
                assertThat(m.command()).as(name).isEqualTo(fields.get("command").asString());
                assertThat(m.cwd()).as(name).isEqualTo(fields.get("cwd").asString());
                assertThat(m.env()).as(name).isEqualTo(jsonMap(fields.get("env")));
            }
            case OpenTcp m -> {
                assertThat(m.host()).as(name).isEqualTo(fields.get("host").asString());
                assertThat(m.port()).as(name).isEqualTo(fields.get("port").asLong());
            }
            case Winch m -> {
                assertThat(m.cols()).as(name).isEqualTo(fields.get("cols").asLong());
                assertThat(m.rows()).as(name).isEqualTo(fields.get("rows").asLong());
            }
            case Signal m -> assertThat(m.name()).as(name).isEqualTo(fields.get("name").asString());
            case Exit m -> assertThat(m.status()).as(name).isEqualTo(fields.get("status").asLong());
            case Window m -> assertThat(m.budget()).as(name).isEqualTo(fields.get("budget").asLong());
            case OpenSftp _, Messages.OpenOk _ -> assertThat(fields.isEmpty()).as(name).isTrue();
        }
    }

    private static void assertCodeAndMessage(String name, long code, String text, JsonNode fields) {
        assertThat(code).as(name).isEqualTo(fields.get("code").asLong());
        assertThat(text).as(name).isEqualTo(fields.get("message").asString());
    }

    @Test
    void encodeRejectsOversizedFields() {
        String longString = "x".repeat(Messages.MAX_STRING + 1);
        assertThatThrownBy(() -> new Signal(longString).encode())
                .isInstanceOf(ProtocolException.class)
                .satisfies(e -> assertThat(((ProtocolException) e).reason()).isEqualTo("field_too_large"));
        Map<String, String> tooMany = new LinkedHashMap<>();
        for (int i = 0; i <= Messages.MAX_MAP_ENTRIES; i++) {
            tooMany.put("K" + i, "v");
        }
        assertThatThrownBy(() -> new OpenExec("cmd", tooMany, "").encode())
                .isInstanceOf(ProtocolException.class)
                .satisfies(e -> assertThat(((ProtocolException) e).reason()).isEqualTo("too_many_entries"));
    }

    @Test
    void openShellCommandRoundTrips() {
        var shell = new Messages.OpenShell(80, 24, "xterm", Map.of("A", "1"), "/w", "dev", new byte[]{0}, "tty");
        Message decoded = Messages.decode(FrameType.OPEN_SHELL, shell.encode());
        assertThat(decoded).isInstanceOfSatisfying(Messages.OpenShell.class,
                m -> assertThat(m.command()).isEqualTo("tty"));
    }

    @Test
    void frameWriteAndReadMaxPayload() throws Exception {
        byte[] payload = new byte[Frame.MAX_PAYLOAD];
        java.util.Arrays.fill(payload, (byte) 0x5a);
        Frame f = new Frame(FrameType.DATA, 7, payload, 3);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        f.write(out);
        assertThat(Frame.read(new ByteArrayInputStream(out.toByteArray()))).isEqualTo(f);
    }

    private static Map<String, String> jsonMap(JsonNode node) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String key : node.propertyNames()) {
            map.put(key, node.get(key).asString());
        }
        return map;
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    @Test
    void aPayloadLengthAboveTwoGigabytes_isAProtocolError() {
        byte[] wire = new Frame(FrameType.DATA, 1, new byte[0]).encoded();
        wire[12] = (byte) 0x80;
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> Frame.decode(wire))
                .isInstanceOf(ProtocolException.class)
                .hasMessageContaining("payload_too_large");
    }
}
