plugins {
    id("com.android.application") version "9.5.1" apply false
    // AGP compiles Kotlin itself; these lines pick the compiler version and add the Compose compiler.
    id("org.jetbrains.kotlin.android") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
}
