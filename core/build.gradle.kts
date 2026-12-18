import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
}

// The generator and the file formats: everything that needs no phone. The Android app (app/) and the desktop app
// (desktop/) both build on it, so it stays Java 17 bytecode that uses nothing Android lacks.
kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// RF card fixtures (firmware files, not ours to ship): the tests read the folder RFCARD_FIXTURES names and skip when
// it is not set.
tasks.withType<Test>().configureEach {
    systemProperty("RFCARD_FIXTURES", System.getenv("RFCARD_FIXTURES").orEmpty())
    // CardSetVerifyTest (tools/verify-cards.sh) reads these; named here so a change of them runs the test again.
    listOf("RFCARD_VERIFY", "RFCARD_VERIFY_BASES", "RFCARD_VERIFY_OUT", "RFCARD_VERIFY_MORE").forEach { name ->
        inputs.property(name, System.getenv(name).orEmpty())
    }
    // CardSetVerifyTest builds a whole firmware's cards on every core at once.
    maxHeapSize = "4g"
}
