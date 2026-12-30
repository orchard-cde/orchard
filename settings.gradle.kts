rootProject.name = "orchard"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

include(
    "core",
    "vine",
    "knothole",
    "roots",
    "harvest",
    "nursery",
    "greenhouse",
    "apiary",
    "trellis",
    "trowel",
    "fence",
    "gateway",
    "woodshed",
    "acorn",
    "integration-tests"
)
