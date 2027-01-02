plugins {
    id("org.springframework.boot")
}

springBoot {
    buildInfo {
        excludes.set(setOf("time"))
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":vine"))
    implementation("net.i2p.crypto:eddsa:0.3.0")
    // Generates the acorn listener's local CA and leaf certificate when none is configured.
    implementation("org.bouncycastle:bcpkix-jdk18on:1.86")
    implementation("org.apache.sshd:sshd-core:2.21.0")
    implementation("org.springframework.boot:spring-boot-restclient")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.security:spring-security-oauth2-jose")
    testImplementation(testFixtures(project(":vine")))
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

// AcornAgentInteropTest builds and runs the Go agent, so its sources are test inputs.
tasks.named<Test>("test") {
    inputs.files(fileTree("../acorn") { include("cmd/**", "internal/**", "protocol/**", "go.mod", "go.sum") })
        .withPropertyName("acornAgentSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
