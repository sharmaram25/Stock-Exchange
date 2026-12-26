import org.teavm.gradle.api.JSModuleType
import org.teavm.gradle.tasks.TeaVMTask

// The exchange as a JavaScript module, compiled from the same Java as the server.
plugins {
    java
    id("org.teavm") version "0.17.1"
}

dependencies {
    implementation(project(":market"))
    implementation(teavm.libs.jso)
    compileOnly("org.teavm:teavm-extension-spi:0.17.1")
    compileOnly("org.jetbrains:annotations:26.0.2") // named by TeaVM's own annotations

    testImplementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.1"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("tools.jackson.core:jackson-databind")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

teavm.js {
    mainClass = "exchange.browser.Main"
    targetFileName = "engine.js"
    moduleType = JSModuleType.ES2015
    addedToWebApp = false
}

// Earlier entries win, and the classes in exchange.browser.jdk must win over TeaVM's own.
tasks.withType<TeaVMTask>().configureEach {
    val others = classpath.from.toList()
    classpath.setFrom(sourceSets.main.get().output, others)
}

// Neither is needed, and TeaVM's processor does not know Java 25.
tasks.compileJava {
    options.annotationProcessorPath = files()
}

// The tests run the compiled module in Node and compare it with the JVM.
tasks.test {
    val module = tasks.generateJavaScript
    inputs.files(module)
    systemProperty("engine.js", layout.buildDirectory.file("generated/teavm/js/engine.js").get().asFile.path)
}
