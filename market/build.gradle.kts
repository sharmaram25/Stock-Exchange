plugins { `java-library` }

// Plain Java like the engine, because the browser edition is compiled from it too.
dependencies {
    api(project(":engine"))
}
