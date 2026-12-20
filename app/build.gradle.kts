import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing: put a `keystore.properties` next to this file (never commit it) with
//   storeFile=../release.jks
//   storePassword=...
//   keyAlias=...
//   keyPassword=...
// Without it, release builds fall back to the local debug keystore so that a personal
// sideloadable APK can still be produced with `./gradlew assembleRelease`.
val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}
val hasReleaseKeystore = keystoreProperties.getProperty("storeFile") != null

// What the APK was built from, for the in-app update check: the commit and whether the working
// tree had uncommitted changes. Read at configuration time; "unknown" when git cannot answer.
val gitCommit: String = runCatching {
    val sha = providers.exec { commandLine("git", "rev-parse", "HEAD"); workingDir = rootDir }.standardOutput.asText.get().trim()
    if (sha.matches(Regex("[0-9a-f]{40}"))) sha else "unknown"
}.getOrDefault("unknown")
val gitDirty: Boolean = runCatching {
    providers.exec { commandLine("git", "status", "--porcelain", "--untracked-files=no"); workingDir = rootDir }
        .standardOutput.asText.get().isNotBlank()
}.getOrDefault(false)

// On Windows the JDK launcher decodes "@" argument files in the platform's native encoding
// while Gradle writes the test worker's classpath file as UTF-8. Under a non-ASCII repository
// path (this project may live in "GNSS流转") the worker then cannot find the test classes.
// Redirecting build outputs to an ASCII path avoids that; override with
// -PgnssBridge.buildRoot=<dir> (it has to stay on the same drive as the repository).
// APK packaging itself is unaffected either way.
val onWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
val asciiPath = rootDir.path.all { it.code in 32..126 }
if (onWindows && !asciiPath) {
    val driveRoot = rootDir.toPath().getRoot()?.toFile() ?: rootDir
    val buildRoot = providers.gradleProperty("gnssBridge.buildRoot").orNull?.let(::File)
        ?: File(driveRoot, ".gradle-ascii-build/gnss-bridge-${rootDir.absolutePath.hashCode().toUInt().toString(16)}")
    layout.buildDirectory.set(File(buildRoot, "app"))
    logger.lifecycle("Non-ASCII project path: build outputs go to ${layout.buildDirectory.get().asFile}")
}

android {
    namespace = "io.github.csn8079.gnssbridge"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.csn8079.gnssbridge"
        minSdk = 31
        targetSdk = 36
        versionCode = 6
        // Overridable only to rehearse an upgrade: build with -PgnssBridge.versionName=1.0.0 and
        // the app's update box sees the real releases as newer.
        versionName = providers.gradleProperty("gnssBridge.versionName").orElse("1.3.0").get()
        buildConfigField("String", "GIT_COMMIT", "\"$gitCommit\"")
        buildConfigField("boolean", "GIT_DIRTY", gitDirty.toString())
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
    }

    signingConfigs {
        if (hasReleaseKeystore) {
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
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (hasReleaseKeystore) "release" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "META-INF/DEPENDENCIES",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
            "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
        )
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(false)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")

    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.5")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // QR code display (zxing core) and in-app scanning (embedded scanner activity).
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.test:monitor:1.8.0")
}

// Copies every APK that has been built into <repo>/dist (git-ignored), which is convenient
// when build outputs were redirected. Usage: `gradlew collectApk` builds both variants first.
val collectApk by tasks.registering(Copy::class) {
    group = "build"
    description = "Builds debug and release APKs and copies them into dist/."
    dependsOn("assembleDebug", "assembleRelease")
    from(layout.buildDirectory.dir("outputs/apk")) {
        include("**/*.apk")
        includeEmptyDirs = false
    }
    into(rootDir.resolve("dist"))
    doLast {
        val files = fileTree(rootDir.resolve("dist")).matching { include("**/*.apk") }.files
        files.forEach { logger.lifecycle("APK ready: ${it.absolutePath}") }
    }
}
