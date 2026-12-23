package dev.orchard.nursery;

/**
 * Where a container grove's engine is: a local engine endpoint, or the pod that runs it.
 *
 * @param engineUrl the local engine's configured endpoint; null for the environment's engine and for a pod
 * @param namespace the pod's namespace; null for a local engine
 * @param podName the pod's name; null for a local engine
 */
public record ContainerAccess(String engineUrl, String namespace, String podName) {}
