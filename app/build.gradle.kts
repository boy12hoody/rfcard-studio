import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing lives outside git: keystore.properties (storeFile, storePassword, keyAlias, keyPassword). Without it
// release builds are unsigned.
val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun git(vararg args: String): String? = runCatching {
    providers.exec {
        workingDir = rootProject.projectDir
        commandLine("git", *args)
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().ifEmpty { null }
}.getOrNull()

android {
    namespace = "im.hiroki.rfcardstudio"
    compileSdk = 37

    defaultConfig {
        applicationId = "im.hiroki.rfcardstudio"
        minSdk = 31
        targetSdk = 37
        versionCode = 14
        versionName = "1.4.1"
        buildConfigField("String", "COMMIT", "\"${git("rev-parse", "--short=8", "HEAD") ?: "unknown"}\"")
    }

    androidResources {
        // The phone's per-app language setting lists these (Android 13 and later).
        generateLocaleConfig = true
        localeFilters += listOf("en", "b+zh+Hant", "b+zh+Hans", "ja")
    }

    signingConfigs {
        if (keystoreProperties.containsKey("storeFile")) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Without keystore.properties the release build is signed with the debug key, so it installs over a
            // debug build; R8 and a non-debuggable runtime make «Find combos» about twice as fast as the debug build.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // A string missing in one of the four languages stops the build.
        error += listOf("MissingTranslation", "ExtraTranslation")
    }
}

// The root helper (helper/, C), built with the NDK into the APK's assets.
val helperOut = layout.buildDirectory.dir("generated/helper")
val buildHelper by tasks.registering(Exec::class) {
    val source = rootProject.file("helper")
    inputs.files(fileTree(source) { include("*.c", "*.h", "build.sh") })
    outputs.dir(helperOut)
    val local = Properties().apply { rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
    environment("ANDROID_HOME", local.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME").orEmpty())
    commandLine("sh", File(source, "build.sh").absolutePath, helperOut.get().asFile.absolutePath)
}
android.sourceSets.getByName("main").assets.srcDir(helperOut.get().asFile)
tasks.named("preBuild") { dependsOn(buildHelper) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation("junit:junit:4.13.2")
    // The real org.json for unit tests: the Android jar they run against has only stubs of it.
    testImplementation("org.json:json:20240303")
}

// RF card fixtures (firmware files, not ours to ship): the tests under im.hiroki.rfcardstudio.rfcard read the folder
// RFCARD_FIXTURES names and skip when it is not set.
tasks.withType<Test>().configureEach {
    systemProperty("RFCARD_FIXTURES", System.getenv("RFCARD_FIXTURES").orEmpty())
    // SubbandCalTest: one phone's own NV backups and calibration (never in the repo), laid out as its comment says.
    systemProperty("RFCARD_SUBBAND", System.getenv("RFCARD_SUBBAND").orEmpty())
    // CardSetVerifyTest builds a whole firmware's cards on every core at once.
    maxHeapSize = "4g"
}
