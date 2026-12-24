package dev.orchard.trowel.command;

import dev.orchard.trowel.client.OrchardClient.FruitInfo;
import dev.orchard.trowel.client.OrchardClient.GroveResponse;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class GroveCommandPrintFruitTest {

    private static String print(String... containerIds) {
        List<FruitInfo> fruits = java.util.Arrays.stream(containerIds)
            .map(id -> new FruitInfo(UUID.randomUUID(), "RIPE", id, "fruit", null))
            .toList();
        GroveResponse grove = new GroveResponse(UUID.randomUUID(), "g", "url", "main", null,
            "FLOURISHING", null, null, fruits, "now", "now", null, null);
        PrintStream original = System.out;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out));
        try {
            GroveCommand.printGrove(grove);
        } finally {
            System.setOut(original);
        }
        return out.toString();
    }

    @Test
    void aContainerIdIsShortenedAndAPodsNameIsNot() {
        assertThat(print("0123456789abcdef0123")).contains("ID:        0123456789ab\n");
        assertThat(print("groves/grove-1234")).contains("ID:        groves/grove-1234\n");
        assertThat(print("g/p", "abc")).contains("ID:        g/p\n", "ID:        abc\n");
    }
}
