package dev.orchard.trowel.command;

import java.nio.file.Files;
import java.nio.file.Path;

public final class FakeServerMain {

    private FakeServerMain() {
    }

    public static void main(String[] args) throws Exception {
        Path jar = Path.of(FakeServerMain.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Files.createFile(jar.resolveSibling("core-ran"));
        System.out.println("fake");
    }
}
