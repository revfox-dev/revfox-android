plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.maven.publish)
}

group = "dev.revfox"
version = "0.2.0"

android {
    namespace = "com.revfox"
    compileSdk = 36

    defaultConfig {
        minSdk = 23
        consumerProguardFiles("consumer-rules.pro")
        // Reported to the backend as `$sdk_version`.
        buildConfigField("String", "SDK_VERSION", "\"$version\"")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // android.util.Log and friends return defaults instead of throwing in
        // plain JVM tests.
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(libs.billing)
    api(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.lifecycle.process)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}

mavenPublishing {
    coordinates("dev.revfox", "revfox-android", version.toString())
    publishToMavenCentral()
    // JitPack builds without a key, so only sign when one is configured.
    if (findProperty("signingInMemoryKey") != null) {
        signAllPublications()
    }

    pom {
        name.set("RevFox")
        description.set("Open-source in-app purchase and subscription infrastructure for Android.")
        url.set("https://github.com/revfox-dev/revfox-android")
        licenses {
            license {
                name.set("MIT")
                url.set("https://opensource.org/licenses/MIT")
            }
        }
        developers {
            developer {
                id.set("revfox-dev")
                name.set("The RevFox Authors")
                url.set("https://revfox.dev")
            }
        }
        scm {
            url.set("https://github.com/revfox-dev/revfox-android")
            connection.set("scm:git:https://github.com/revfox-dev/revfox-android.git")
            developerConnection.set("scm:git:ssh://git@github.com/revfox-dev/revfox-android.git")
        }
    }
}
