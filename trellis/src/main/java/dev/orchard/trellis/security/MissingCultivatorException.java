package dev.orchard.trellis.security;

public class MissingCultivatorException extends RuntimeException {

    public MissingCultivatorException() {
        super("No authenticated cultivator on the request");
    }
}
