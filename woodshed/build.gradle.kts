plugins {
    id("org.springframework.boot")
    id("me.champeau.jmh")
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

jmh {
    jmhVersion.set("1.37")
    fork.set(1)
    resultFormat.set("JSON")
    resultsFile.set(layout.buildDirectory.file("results/jmh/results.json").get().asFile)
    // Without this a benchmark that throws is only logged and the task passes.
    failOnError.set(true)
    // -Pjmh.include=<regex,...> selects benchmarks; -Pjmh.quick checks that they run, its numbers mean nothing.
    // The plugin joins several includes with commas into one regex that matches nothing, so they are joined here.
    providers.gradleProperty("jmh.include").orNull?.let { include ->
        includes.set(listOf(include.split(",").joinToString("|") { "(?:$it)" }))
    }
    if (providers.gradleProperty("jmh.quick").isPresent) {
        warmupIterations.set(0)
        iterations.set(1)
        timeOnIteration.set("200ms")
    }
}
