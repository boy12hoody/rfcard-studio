import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

// The desktop app (macOS, Windows, Linux): the generator of core/ with its own way to the modem, DIAG over USB or
// through adb (im.hiroki.rfcardstudio.diag). Java 25: the USB library calls the system's USB API through the foreign
// function interface, so there is no native library to ship.
kotlin {
    jvmToolchain(25)
}

val appVersion = "1.4.4"

sourceSets.main {
    // The built-in 5G pack and the font are the Android app's own files; nothing else of its folders comes along.
    resources.srcDir(rootProject.file("app/src/main/assets"))
    resources.srcDir(rootProject.file("app/src/main/res/font"))
    resources.include("myron-5g.txt", "licenses/**", "*.ttf")
}

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")
    implementation("net.codecrete.usb:java-does-usb:1.3.0")
    implementation("com.fazecast:jSerialComm:2.11.4")

    testImplementation("junit:junit:4.13.2")
}

compose.desktop {
    application {
        mainClass = "im.hiroki.rfcardstudio.desktop.MainKt"
        jvmArgs("--enable-native-access=ALL-UNNAMED", "-Drfcardstudio.version=$appVersion")
        providers.gradleProperty("smoke").orNull?.let { jvmArgs("-Drfcardstudio.smoke=$it") }
        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "RFCard Studio"
            packageVersion = appVersion
            description = "Adds LTE CA, EN-DC and NR-CA combos to a Qualcomm phone's RF card"
            licenseFile.set(rootProject.file("LICENSE"))
            // java.prefs keeps the settings; jdk.unsupported is what the USB and serial libraries ask for.
            modules("java.prefs", "jdk.unsupported")
            macOS { bundleID = "im.hiroki.rfcardstudio.desktop" }
            windows { menuGroup = "RFCard Studio"; upgradeUuid = "6f0b7f0e-3a55-4c0b-9a4e-2f6c5d7c41a8" }
            linux { packageName = "rfcard-studio" }
        }
    }
}

tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // StudioTest runs the window's round on a real phone's cards: the fixtures of core's tests, skipped without them.
    systemProperty("RFCARD_FIXTURES", System.getenv("RFCARD_FIXTURES").orEmpty())
    maxHeapSize = "2g"
}
