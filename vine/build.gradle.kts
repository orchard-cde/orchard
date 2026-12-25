plugins {
    `java-library`
    `java-test-fixtures`
}

dependencies {
    // SshVine is built from a VmPlot (#215): the vine translates
    // the domain plot into transport primitives itself, so providers hand it a plot rather than
    // destructuring one. SshExecutor stays primitive and package-private.
    api(project(":core"))
    // PodExec takes an ApiClient, so the client is part of vine's API.
    api("io.kubernetes:client-java:28.0.0")
    // PodExec buffers a process's output in okio's Pipe; the version is the Kubernetes client's.
    implementation("com.squareup.okio:okio:3.18.1")
    // SshExecutor logs command execution/failures over SSH.
    implementation("org.slf4j:slf4j-api")
    // RetryTemplate, for Kubernetes API calls.
    implementation("org.springframework:spring-core")

    // FakeExecServer, for the tests of every module that execs into pods.
    testFixturesApi("com.squareup.okhttp3:mockwebserver3:5.5.0")
    testImplementation("org.springframework:spring-test")
    testRuntimeOnly("org.slf4j:slf4j-simple")
}
