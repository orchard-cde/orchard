package dev.orchard.nursery;

/** A provider configuration map failed validation or binding. */
public class ProviderConfigurationException extends IllegalArgumentException {

    public ProviderConfigurationException(String typeId, String detail) {
        super(typeId + " config: " + detail);
    }

    public ProviderConfigurationException(String typeId, String detail, Throwable cause) {
        super(typeId + " config: " + detail, cause);
    }
}
