import java.util.Properties

plugins {
    id("com.android.application")
}

// Optional release signing. Create keystore.properties next to this project's settings file:
//   storeFile=/path/to/tvhome.jks
//   storePassword=...
//   keyAlias=...
//   keyPassword=...
// Without it, release builds are left unsigned and debug builds use the debug key.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.tejas.tvhome"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tejas.tvhome"
        minSdk = 21
        targetSdk = 36
        versionCode = 26
        versionName = "1.25"
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile").removePrefix("../"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystoreProps.isNotEmpty()) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
