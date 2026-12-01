plugins {
    java
    id("org.springframework.boot") version "4.2.0" apply false
    id("io.spring.dependency-management") version "1.1.7" apply false
    id("org.graalvm.buildtools.native") version "1.1.19" apply false
    id("me.champeau.jmh") version "0.7.4" apply false
}

// OpenRewrite is opt-in. Its artifacts live on the Code Genome Project repository, which needs a
// download token, so gradle/openrewrite.gradle is applied only when the token is present and every
// other build never touches that repository. See CONTRIBUTING.md.
if (providers.gradleProperty("codegenomePassword").isPresent) {
    apply(from = "gradle/openrewrite.gradle")
}

allprojects {
    group = "dev.orchard"
    version = providers.gradleProperty("releaseVersion").orElse("0.1.0-SNAPSHOT").get()

    repositories {
        mavenCentral()
    }
}

subprojects {
    apply(plugin = "java")
    apply(plugin = "io.spring.dependency-management")

    the<io.spring.gradle.dependencymanagement.dsl.DependencyManagementExtension>().apply {
        imports {
            mavenBom("org.springframework.boot:spring-boot-dependencies:4.2.0")
        }
    }

    java {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(25))
        }
    }

    dependencies {
        testImplementation("org.assertj:assertj-core:3.27.7")
        testImplementation(platform("org.junit:junit-bom:6.1.3"))
        testImplementation("org.junit.jupiter:junit-jupiter")
        testImplementation("org.mockito:mockito-core:5.24.0")
        testImplementation("org.mockito:mockito-junit-jupiter:5.24.0")
        testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<JavaCompile> {
        options.compilerArgs.add("-parameters")
    }

    tasks.withType<Test> {
        useJUnitPlatform()
    }
}

tasks.register<Copy>("install") {
    description = "Builds and installs native executables into ~/.orchard/bin/"
    group = "distribution"

    val installDir = File(System.getProperty("user.home"), ".orchard/bin")

    dependsOn(":trellis:nativeCompile", ":trowel:nativeCompile")

    from(project(":trellis").layout.buildDirectory.dir("native/nativeCompile"))
    from(project(":trowel").layout.buildDirectory.dir("native/nativeCompile"))
    into(installDir)
}
