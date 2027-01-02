import java.security.MessageDigest
import java.util.HexFormat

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

// Trellis carries no acorn binary, only its version and the SHA-256 of each one, which it checks
// its download against. The release publishes the same files that are hashed here: it builds them
// once and passes their directory as -PacornPrebuiltDir. Otherwise :acorn builds them, so building
// trellis needs a Go toolchain.
val acornVersion = project(":acorn").version.toString()
val acornPrebuiltDir = providers.gradleProperty("acornPrebuiltDir").orNull
val acornBinaryDir = acornPrebuiltDir?.let { rootProject.file(it) }
    ?: project(":acorn").layout.buildDirectory.dir("agent/$acornVersion").get().asFile

val acornChecksums = tasks.register("acornChecksums") {
    description = "Records the SHA-256 of the acorn binaries"
    if (acornPrebuiltDir == null) {
        dependsOn(project(":acorn").tasks.named("buildAgent"))
    }
    val version = acornVersion
    val binaries = listOf("amd64", "arm64").associateWith { File(acornBinaryDir, "orchard-acorn-linux-$it") }
    val out = layout.buildDirectory.dir("generated/acorn")
    inputs.property("version", version)
    inputs.files(binaries.values)
    outputs.dir(out)
    doLast {
        val hashes = binaries.entries.joinToString("") { (arch, file) ->
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            "linux-$arch=" + HexFormat.of().formatHex(digest) + "\n"
        }
        val resource = out.get().file("acorn/acorn.properties").asFile
        resource.parentFile.mkdirs()
        resource.writeText("version=$version\n$hashes")
    }
}

tasks.named<Copy>("processResources") {
    from(acornChecksums)
}

// A source build reads the binaries it just built; there is no release to download them from.
tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootRun") {
    if (System.getenv("ORCHARD_ACORN_BINARY_DIR") == null) {
        systemProperty("orchard.acorn.binary-dir", acornBinaryDir.absolutePath)
    }
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
