import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipInputStream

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

// The Android app's version (app/build.gradle.kts versionName): one release holds both.
val appVersion = "1.4.11"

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

// -PbundleAdb puts adb beside the packaged app, for a computer that has none: Google's own build out of platform-tools
// (adb is Apache 2.0; the SDK's licence leaves its open source parts to their own, section 3.5), with its NOTICE. The
// app uses it only where it finds no adb otherwise (diag/Adb.kt). Nothing of it is in the repository.
abstract class FetchAdb : DefaultTask() {
    @get:Input abstract val url: Property<String>
    @get:Input abstract val sha256: Property<String>
    @get:Input abstract val names: ListProperty<String>
    @get:OutputDirectory abstract val into: DirectoryProperty

    @TaskAction
    fun fetch() {
        val bytes = URI(url.get()).toURL().openStream().use { it.readBytes() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(digest == sha256.get()) { "${url.get()} is not the file expected: sha256 $digest" }
        val folder = into.get().asFile.apply { deleteRecursively(); mkdirs() }
        ZipInputStream(bytes.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.forEach { entry ->
                val name = entry.name.substringAfterLast('/')
                if (!entry.isDirectory && name in names.get()) {
                    File(folder, name).apply { writeBytes(zip.readBytes()); if (name.startsWith("adb")) setExecutable(true, false) }
                }
            }
        }
        check(folder.list().orEmpty().size == names.get().size) { "platform-tools has not all of ${names.get()}" }
    }
}

val adbTools = "37.0.4"
val hostOs = System.getProperty("os.name").orEmpty().let { name ->
    when {
        name.startsWith("Windows") -> "windows"
        name.startsWith("Mac") -> "macos"
        else -> "linux"
    }
}
val bundleAdb = providers.gradleProperty("bundleAdb").isPresent
val adbResources = layout.buildDirectory.dir("adb-resources")
val fetchAdb by tasks.registering(FetchAdb::class) {
    val (archive, sum) = when (hostOs) {
        "windows" -> "win" to "03970b47fa3fa4115287c1ed1a47226bbee4d7af467abf42b31ddcdbac02722a"
        "macos" -> "darwin" to "afc79bd65189cd57bbd55ee86cecbf5ceac7df986eb44c089fe20b2797112045"
        else -> "linux" to "dc3b78d8707b2163a510bc6a4715315e7735df71282d5112544fceeb96ad9ec8"
    }
    url = "https://dl.google.com/android/repository/platform-tools_r$adbTools-$archive.zip"
    sha256 = sum
    names = if (hostOs == "windows") listOf("adb.exe", "AdbWinApi.dll", "AdbWinUsbApi.dll", "NOTICE.txt") else listOf("adb", "NOTICE.txt")
    // Compose takes what is under <root>/<system>/ into the app's resources folder.
    into = adbResources.map { it.dir("$hostOs/adb") }
}
if (bundleAdb) tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(fetchAdb) }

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
            if (bundleAdb) appResourcesRootDir.set(adbResources)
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
