plugins {
    id("org.springframework.boot")
    id("me.champeau.jmh")
}

configurations.all {
    // AWS SDK service modules pull apache-client and netty-nio-client transitively.
    // We use UrlConnectionHttpClient, so exclude both.
    exclude(group = "software.amazon.awssdk", module = "apache-client")
    exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
}

springBoot {
    buildInfo {
        excludes.set(setOf("time"))
    }
}

dependencies {
    developmentOnly("org.springframework.boot:spring-boot-devtools")

    implementation(project(":core"))
    implementation(project(":roots"))
    implementation(project(":harvest"))
    implementation(project(":nursery"))
    implementation(project(":vine"))
    implementation(project(":knothole"))
    implementation(project(":greenhouse"))
    implementation(project(":apiary"))
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.postgresql:postgresql")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server") // for default credential chain (web-identity tokens)
    implementation("org.springframework.boot:spring-boot-starter-restclient")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-websocket")

    // AWS SDK needed to wire Ec2Client / Ec2Operations / Ec2InstanceWaiter beans in NurseryConfig.
    // nursery declares these as `implementation` (not `api`), so we must repeat them here.
    implementation(platform("software.amazon.awssdk:bom:2.61.4"))
    implementation("software.amazon.awssdk:ec2")
    implementation("software.amazon.awssdk:url-connection-client")

    runtimeOnly("com.h2database:h2")
    runtimeOnly("software.amazon.awssdk:sts")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
}

jmh {
    jmhVersion.set("1.37")
    fork.set(1)
    resultFormat.set("JSON")
    resultsFile.set(layout.buildDirectory.file("results/jmh/results.json").get().asFile)
}

tasks.named<Test>("test") {
    val knotholeDir = layout.buildDirectory.dir("test-knothole").get().asFile
    systemProperty("orchard.knothole.vault-path", File(knotholeDir, "vault").absolutePath)
    systemProperty("orchard.knothole.master-key-path", File(knotholeDir, "master.key").absolutePath)
}

// Package the static acorn binaries built by :acorn as classpath resources
// (/acorn/orchard-acorn-linux-<arch>), so trellis can install the matching one
// into a container grove. Building trellis therefore needs a Go toolchain.
val acornVersion = project(":acorn").version.toString()
tasks.named<Copy>("processResources") {
    dependsOn(project(":acorn").tasks.named("buildAgent"))
    from(project(":acorn").layout.buildDirectory.dir("agent/$acornVersion")) {
        include("orchard-acorn-linux-amd64", "orchard-acorn-linux-arm64")
        into("acorn")
    }
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
