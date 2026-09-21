// Root build script. Plugin versions are declared here (with `apply false`) and
// applied per-module in sdk/build.gradle.kts. Keep this file free of module-specific logic.
plugins {
    id("com.android.library") version "8.6.1" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.21" apply false
}

tasks.register("clean", Delete::class) {
    delete(rootProject.layout.buildDirectory)
}
