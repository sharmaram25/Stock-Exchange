plugins {
    java
    id("org.springframework.boot") version "4.2.1"
}

dependencies {
    implementation(project(":engine"))
    implementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-websocket")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.flywaydb:flyway-core")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // A real PostgreSQL started from a jar, so tests need no Docker.
    testImplementation(platform("io.zonky.test.postgres:embedded-postgres-binaries-bom:18.7.0"))
    testImplementation("io.zonky.test:embedded-postgres:2.2.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.bootJar {
    archiveFileName = "exchange.jar"
}

// The built trading screen, when there is one, is served by the server itself.
tasks.bootJar {
    from("../web/dist") { into("BOOT-INF/classes/static") }
}

tasks.register<JavaExec>("demo") {
    description = "Runs the whole exchange on http://localhost:8080 with no Docker or PostgreSQL installed."
    group = "application"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "exchange.server.Demo"
    workingDir = rootDir
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
}
