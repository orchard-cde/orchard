import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    java
}

sourceSets {
    create("integrationTest") {
        compileClasspath += sourceSets.main.get().output
        runtimeClasspath += sourceSets.main.get().output
    }
}

configurations["integrationTestImplementation"].extendsFrom(configurations["implementation"])
configurations["integrationTestRuntimeOnly"].extendsFrom(configurations["runtimeOnly"])

dependencies {
    "integrationTestRuntimeOnly"("com.h2database:h2")

    "integrationTestImplementation"("info.picocli:picocli:4.7.7")
    "integrationTestImplementation"("io.micrometer:micrometer-core")
    "integrationTestImplementation"("org.assertj:assertj-core:3.27.7")
    "integrationTestImplementation"("org.apache.sshd:sshd-core:2.21.0")
    "integrationTestImplementation"("org.awaitility:awaitility:4.4.1")
    "integrationTestImplementation"(platform("org.junit:junit-bom:6.1.3"))
    "integrationTestImplementation"("org.junit.jupiter:junit-jupiter")
    "integrationTestRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    "integrationTestImplementation"("org.springframework.boot:spring-boot-restclient")
    "integrationTestImplementation"("org.springframework.boot:spring-boot-resttestclient")
    "integrationTestImplementation"("org.springframework.boot:spring-boot-starter-test")

    "integrationTestImplementation"("org.springframework.boot:spring-boot-starter-webmvc-test")
    "integrationTestImplementation"("org.springframework:spring-jdbc")
    "integrationTestImplementation"("org.springframework.security:spring-security-oauth2-core")
    "integrationTestImplementation"("org.springframework.security:spring-security-test")
    "integrationTestImplementation"("org.testcontainers:testcontainers:2.0.5")
    "integrationTestImplementation"("org.testcontainers:testcontainers-junit-jupiter:2.0.5")
    "integrationTestImplementation"("org.testcontainers:testcontainers-localstack:2.0.5")
    "integrationTestImplementation"(platform("software.amazon.awssdk:bom:2.61.4"))
    "integrationTestImplementation"("software.amazon.awssdk:ec2")
    "integrationTestImplementation"("software.amazon.awssdk:url-connection-client")
    implementation(project(":trellis"))
    implementation(project(":trowel"))
    implementation(project(":core"))
    implementation(project(":nursery"))
    implementation(project(":vine"))
    implementation(project(":fence"))
    // After trellis: both ship an application.yml, and the first on the classpath wins.
    implementation(project(":woodshed"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
}

val qemuBaseImage = file("/tmp/orchard/images/ubuntu-22.04-base.qcow2")
val qemuRequired = providers.gradleProperty("orchard.e2e.require-qemu").map(String::toBoolean).getOrElse(false)
val qemuImgOnPath = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, "qemu-img").canExecute() }

val prepareQemuBaseImage = tasks.register<Exec>("prepareQemuBaseImage") {
    description = "Downloads the QEMU base image used by the VM integration tests; skipped without qemu-img unless QEMU is required"
    commandLine(rootProject.file("scripts/setup-base-image.sh"), "--image-path", qemuBaseImage.parent)
    onlyIf { !qemuBaseImage.exists() && (qemuRequired || qemuImgOnPath) }
}

tasks.register<Test>("integrationTest") {
    description = "Runs integration tests with real QEMU VMs"
    group = "verification"
    testClassesDirs = sourceSets["integrationTest"].output.classesDirs
    classpath = sourceSets["integrationTest"].runtimeClasspath
    useJUnitPlatform()
    dependsOn(prepareQemuBaseImage, ":gateway:bootJar", ":woodshed:bootJar", ":acorn:buildAgent")
    // A source build has no release for trellis to download acorn from.
    systemProperty("orchard.acorn.binary-dir", project(":acorn").layout.buildDirectory
        .dir("agent/${project(":acorn").version}").get().asFile.absolutePath)
    systemProperty("junit.jupiter.execution.timeout.default", "15m")
    systemProperty("orchard.e2e.require-qemu", providers.gradleProperty("orchard.e2e.require-qemu").getOrElse("false"))
    systemProperty("orchard.e2e.require-container", providers.gradleProperty("orchard.e2e.require-container").getOrElse("false"))
    systemProperty("orchard.e2e.require-kubernetes", providers.gradleProperty("orchard.e2e.require-kubernetes").getOrElse("false"))
    // The same default as scripts/setup-kind-e2e.sh.
    systemProperty("orchard.e2e.kubeconfig", providers.environmentVariable("ORCHARD_E2E_KUBECONFIG")
        .getOrElse("${System.getProperty("user.home")}/.kube/orchard-e2e.config"))
    // Run as a subprocess, so the gateway's application.yml stays off the test classpath.
    systemProperty("orchard.e2e.gateway-jar", project(":gateway").layout.buildDirectory
        .file("libs/gateway-${project(":gateway").version}.jar").get().asFile.absolutePath)
    // Run in the kind cluster, for pod groves to pull through.
    systemProperty("orchard.e2e.woodshed-jar", project(":woodshed").layout.buildDirectory
        .file("libs/woodshed-${project(":woodshed").version}.jar").get().asFile.absolutePath)
    systemProperty("orchard.qemu.base-image-path", qemuBaseImage.absolutePath)
    val knotholeDir = layout.buildDirectory.dir("integration-test-knothole").get().asFile
    systemProperty("orchard.knothole.vault-path", File(knotholeDir, "vault").absolutePath)
    systemProperty("orchard.knothole.master-key-path", File(knotholeDir, "master.key").absolutePath)
    systemProperty("orchard.e2e.branch",providers.gradleProperty("orchard.e2e.branch").getOrElse("main"))
    testLogging {
        events("skipped", "failed", "standard_error")
        exceptionFormat = TestExceptionFormat.FULL
    }
}
