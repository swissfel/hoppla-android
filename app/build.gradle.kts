plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ch.psi.hoppla.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "ch.psi.hoppla"
        minSdk = 26
        targetSdk = 35
        versionCode = 13
        versionName = "0.4.7"
    }

    signingConfigs {
        // CI signs with a fixed key (repository secrets) so that updates install over older versions.
        create("release") {
            val ks = System.getenv("HOPPLA_KEYSTORE")
            if (ks != null && file(ks).exists()) {
                storeFile = file(ks)
                storePassword = System.getenv("HOPPLA_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("HOPPLA_KEY_ALIAS") ?: "hoppla"
                keyPassword = System.getenv("HOPPLA_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (System.getenv("HOPPLA_KEYSTORE") != null) signingConfigs.getByName("release")
                            else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging { resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF") }
}

dependencies {
    implementation(project(":core"))
    implementation("androidx.webkit:webkit:1.12.1")
}
