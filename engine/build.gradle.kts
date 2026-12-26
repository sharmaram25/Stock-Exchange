plugins {
    `java-library`
}

// No runtime dependencies: everything here is the JDK or test-only.
dependencies {
    testImplementation(platform("org.junit:junit-bom:5.14.5"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("net.jqwik:jqwik:1.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
