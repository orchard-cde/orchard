package dev.orchard.gateway.relay;

import dev.orchard.vine.PodExec;
import dev.orchard.vine.PodRef;

import java.io.IOException;
import java.util.List;

/** Starts a process in a pod. Production uses {@link PodExec}; tests script the session. */
@FunctionalInterface
interface PodExecOpener {

    PodExec.Session open(PodRef pod, List<String> argv, boolean stdin, boolean tty) throws IOException;
}
