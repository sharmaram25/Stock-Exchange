plugins {
    `java-library`
    id("me.champeau.jmh") version "0.7.4"
}

// No runtime dependencies: everything here is the JDK or test-only.
dependencies {
    testImplementation(platform("org.junit:junit-bom:5.14.5"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("net.jqwik:jqwik:1.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// ./gradlew :engine:jmh -Ponly=<name pattern> -Pprof=gc
jmh {
    jmhVersion = "1.37"
    fork = 2
    warmupIterations = 5
    warmup = "1s"
    iterations = 5
    timeOnIteration = "1s"
    providers.gradleProperty("only").orNull?.let { includes = listOf(it) }
    providers.gradleProperty("prof").orNull?.let { profilers = listOf(it) }
}

// ./gradlew :engine:test --tests '*ClusterSimulationTest' -Pseeds=100000, or -Pseed=... to repeat one run
tasks.test {
    listOf("seed", "seeds").forEach { name ->
        providers.gradleProperty(name).orNull?.let { systemProperty(name, it) }
    }
}
