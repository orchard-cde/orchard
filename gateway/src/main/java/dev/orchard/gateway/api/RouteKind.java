package dev.orchard.gateway.api;

import com.fasterxml.jackson.annotation.JsonProperty;

/** The wire's {@code kind}, naming the {@link RouteConnectionDetails} the rest of a route binds to. */
public enum RouteKind {
    @JsonProperty("vm") VM(RouteConnectionDetails.Vm.class),
    @JsonProperty("container") CONTAINER(RouteConnectionDetails.Container.class),
    @JsonProperty("pod") POD(RouteConnectionDetails.Pod.class);

    private final Class<? extends RouteConnectionDetails> detailsType;

    RouteKind(Class<? extends RouteConnectionDetails> detailsType) {
        this.detailsType = detailsType;
    }

    Class<? extends RouteConnectionDetails> detailsType() {
        return detailsType;
    }
}
