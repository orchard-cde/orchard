description = "Acorn - Go agent injected into container groves for SSH parity"

val agentVersion = project.version.toString()
val agentOutDir = layout.buildDirectory.dir("agent/$agentVersion")

val goTest = tasks.register<Exec>("goTest") {
    group = "verification"
    description = "Runs Go tests for the acorn agent"
    workingDir = projectDir
    commandLine("go", "test", "./...")
}

fun registerBuild(os: String, arch: String) = tasks.register<Exec>("buildAgent${arch.replaceFirstChar { it.uppercase() }}") {
    group = "build"
    description = "Builds the acorn agent for $os/$arch"
    workingDir = projectDir
    val out = agentOutDir.map { it.file("orchard-acorn-$os-$arch") }
    inputs.dir("cmd")
    inputs.dir("internal")
    inputs.file("go.mod")
    inputs.file("go.sum")
    outputs.file(out)
    environment("CGO_ENABLED", "0")
    environment("GOOS", os)
    environment("GOARCH", arch)
    // No VCS stamp, which differs with the depth and tags of the checkout.
    commandLine("go", "build", "-trimpath", "-buildvcs=false", "-ldflags", "-s -w -X main.version=$agentVersion", "-o", out.get().asFile.absolutePath, "./cmd/orchard-acorn")
}

val buildAgentAmd64 = registerBuild("linux", "amd64")
val buildAgentArm64 = registerBuild("linux", "arm64")

val buildAgent = tasks.register("buildAgent") {
    group = "build"
    description = "Builds the acorn agent for all supported targets"
    dependsOn(buildAgentAmd64, buildAgentArm64)
}

tasks.named("check") {
    dependsOn(goTest)
}

tasks.named("build") {
    dependsOn(buildAgent)
}
