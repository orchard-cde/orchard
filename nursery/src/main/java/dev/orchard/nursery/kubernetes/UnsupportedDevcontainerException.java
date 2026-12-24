package dev.orchard.nursery.kubernetes;

/** A devcontainer asks for something a pod grove cannot give. The message names the property. */
class UnsupportedDevcontainerException extends RuntimeException {

    UnsupportedDevcontainerException(String message) {
        super(message);
    }
}
