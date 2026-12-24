plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
}

// Pushes need a Firebase project of your own. Its settings file isn't in the repository, and
// without it the app builds and works, just with no pushes. The README has the steps.
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

// Android only installs a build over one with a lower number. The time of the commit always goes up,
// and is the same wherever it's built. Counted from 2026, which leaves room until 2094.
val secondsSince2026 = providers.exec { commandLine("git", "log", "-1", "--format=%ct") }
    .standardOutput.asText.map { (it.trim().toLong() - 1_767_225_600).toInt() }

android {
    namespace = "com.tealamore.nudge"
    // The app works on Android 17 while targeting 16. Targeting 17 would add a "nearby devices"
    // permission prompt before it could reach an assistant on the home network.
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tealamore.nudge"
        // The Pixel 7a shipped with Android 13.
        minSdk = 33
        targetSdk = 36
        versionCode = secondsSince2026.get()
        versionName = "1.0"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { test ->
                test.testLogging {
                    events("failed")
                    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                }
            }
        }
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
    lint {
        // Lint's security checks (exported parts, pending intents, backups) stop the build.
        abortOnError = true
        // "A newer version exists" would break the build on a day nothing here changed.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.material)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.okhttp)
    implementation(libs.androidx.work.runtime)
    implementation(libs.firebase.messaging)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.work.testing)
}
