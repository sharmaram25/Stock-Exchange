plugins {
    java
    id("org.springframework.boot") version "4.2.1"
}

dependencies {
    implementation(project(":market"))
    implementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-websocket")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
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

tasks.register("fetchDependencies") {
    description = "Downloads everything the server is built from. The Docker build retries this step on its own."
    val libraries = sourceSets.main.map { it.compileClasspath + it.runtimeClasspath }
    doLast { libraries.get().files }
}

fun demo(name: String, about: String, vararg defaults: String) = tasks.register<JavaExec>(name) {
    description = about
    group = "application"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "exchange.server.Demo"
    workingDir = rootDir
    args(*defaults)
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
}
demo("demo", "Runs the whole exchange on http://localhost:8080 with no Docker or PostgreSQL installed.")
demo("demoCluster", "The same with three machines that replace each other.", "8080", "0s", "3")

fun benchmark(name: String, main: String, about: String) = tasks.register<JavaExec>(name) {
    description = about
    group = "benchmark"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = main
    workingDir = rootDir
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
    // -Pjfr=recording.jfr profiles the run; -Prates=1000,2000 replaces the default load steps.
    // -Pgc=G1 or -Pgc=Z picks the garbage collector; -PsnapshotEvery=N sets commands between snapshots.
    providers.gradleProperty("jfr").orNull?.let { jvmArgs("-XX:StartFlightRecording=settings=profile,filename=$it") }
    providers.gradleProperty("gc").orNull?.let { jvmArgs("-XX:+Use${it}GC") }
    providers.gradleProperty("snapshotEvery").orNull?.let { systemProperty("snapshotEvery", it) }
    providers.gradleProperty("rates").orNull?.let { args(it) }
}
benchmark("loadCore", "exchange.server.bench.CoreLoad", "Open-loop load on queue, log, fsync and engine, without HTTP.")
benchmark("loadHttp", "exchange.server.bench.HttpLoad", "Open-loop load on the whole server over HTTP.")
benchmark("recovery", "exchange.server.bench.RecoveryTime", "Recovery time by log size.")
