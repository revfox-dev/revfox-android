plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.revfox.sample"
    compileSdk = 36

    defaultConfig {
        // Google Play only returns products to the app that owns them, so to
        // buy from the sample set `revfox.applicationId` to your Play Console
        // app's package name.
        applicationId = providers.gradleProperty("revfox.applicationId").getOrElse("com.revfox.sample")
        minSdk = 23
        targetSdk = 36
        versionCode = providers.gradleProperty("revfox.versionCode").getOrElse("1").toInt()
        versionName = "1.0"

        // Prefill the configuration fields; both can be edited in the app.
        buildConfigField("String", "REVFOX_API_KEY", "\"${providers.gradleProperty("revfox.apiKey").getOrElse("")}\"")
        buildConfigField(
            "String",
            "REVFOX_BASE_URL",
            "\"${providers.gradleProperty("revfox.baseUrl").getOrElse("http://127.0.0.1:8081")}\"",
        )
    }

    // Play refuses purchases from a build it cannot match to the app
    // (`responseCode 5: Please ensure the app is signed correctly`), so when a
    // keystore is configured the debug build is signed with it — your upload
    // key. Kept in ~/.gradle/gradle.properties, never in the repo.
    val keystore = providers.gradleProperty("revfox.signing.storeFile").orNull
    if (keystore != null) {
        signingConfigs {
            create("play") {
                storeFile = file(keystore)
                storePassword = providers.gradleProperty("revfox.signing.storePassword").get()
                keyAlias = providers.gradleProperty("revfox.signing.keyAlias").get()
                keyPassword = providers.gradleProperty("revfox.signing.keyPassword").get()
            }
        }
        buildTypes {
            getByName("debug") {
                signingConfig = signingConfigs.getByName("play")
            }
            getByName("release") {
                signingConfig = signingConfigs.getByName("play")
            }
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":revfox"))
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
}
