plugins {
    // Downloads the right JDK when it is not installed.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "replay-exchange"
include("engine", "market", "server", "browser")
