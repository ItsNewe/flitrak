import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// OpenSky API client (https://opensky-network.org/my-opensky/account), optional: anonymous without
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "com.arca.flitrak"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.arca.flitrak"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "OPENSKY_CLIENT_ID", "\"${localProps.getProperty("opensky.clientId", "")}\"")
        buildConfigField("String", "OPENSKY_CLIENT_SECRET", "\"${localProps.getProperty("opensky.clientSecret", "")}\"")
        // daily API credits of the account, 0 = OpenSky default (4000 logged in, 400 anonymous)
        buildConfigField("int", "OPENSKY_DAILY_CREDITS", localProps.getProperty("opensky.dailyCredits", "0"))
        // ArcGIS Location Platform API key for close-up imagery, optional: Sentinel-2 at every zoom without
        buildConfigField("String", "ARCGIS_KEY", "\"${localProps.getProperty("arcgis.apikey", "")}\"")
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.tv.foundation)
    implementation(libs.androidx.tv.material)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}