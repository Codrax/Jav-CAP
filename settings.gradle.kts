rootProject.name = "Jav-CAP"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

// The link protocol (TLS + pairing auth), INI parsing and the debug UI tabs come from the device module's repo,
// checked out next to this one: ../Jav-DCM.
includeBuild("../Jav-DCM")

include(":service")
