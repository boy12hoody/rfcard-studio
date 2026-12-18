plugins {
    id("com.android.application") version "9.5.1" apply false
    // AGP compiles Kotlin itself; these lines pick the compiler version and add the Compose compiler.
    id("org.jetbrains.kotlin.android") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    // core (the generator and the file formats, which the Android app and the desktop app share) and desktop are JVM
    // modules.
    id("org.jetbrains.kotlin.jvm") version "2.4.21" apply false
    id("org.jetbrains.compose") version "1.13.0" apply false
}
