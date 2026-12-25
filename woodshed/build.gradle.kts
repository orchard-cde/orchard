plugins {
    id("org.springframework.boot")
}

springBoot {
    buildInfo {
        excludes.set(setOf("time"))
    }
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
