plugins {
    `java-library`
}

dependencies {
    // SshVine is built from a VmPlot (#215): the vine translates
    // the domain plot into transport primitives itself, so providers hand it a plot rather than
    // destructuring one. SshExecutor stays primitive and package-private.
    api(project(":core"))
    // PodExec takes a KubernetesClient, so the client is part of vine's API.
    api("io.fabric8:kubernetes-client:8.0.0") {
        // The Vert.x transport loses the exit status of an exec whose output is large when the server
        // closes the connection behind it; OkHttp, below, does not.
        exclude(group = "io.fabric8", module = "kubernetes-httpclient-vertx-5")
    }
    runtimeOnly("io.fabric8:kubernetes-httpclient-okhttp:8.0.0")
    // SshExecutor logs command execution/failures over SSH.
    implementation("org.slf4j:slf4j-api")

    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.0")
    testRuntimeOnly("org.slf4j:slf4j-simple")
}
