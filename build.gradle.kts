subprojects {
    group = "exchange"

    repositories { mavenCentral() }

    plugins.withType<JavaPlugin> {
        extensions.configure<JavaPluginExtension> {
            toolchain { languageVersion = JavaLanguageVersion.of(25) }
        }
        tasks.withType<JavaCompile>().configureEach {
            options.encoding = "UTF-8"
            options.compilerArgs.addAll(listOf("-Xlint:all,-processing,-serial", "-Werror"))
        }
        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            maxParallelForks = (Runtime.getRuntime().availableProcessors() / 4).coerceAtLeast(1)
            testLogging {
                events("failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }
}
