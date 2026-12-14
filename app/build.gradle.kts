plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.shiati.libraryvault"
    compileSdk = 35
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "com.shiati.libraryvault"
        minSdk = 26
        targetSdk = 35
        versionCode = 13
        versionName = "7.6"
    }
    signingConfigs {
        create("release") {
            val ksPath = System.getenv("SHIATI_LIBRARY_VAULT_RELEASE_KEYSTORE")
                ?: "${System.getProperty("user.home")}/.android/release-keys/shiati-library-vault/shiati-library-vault-release.p12"
            if (file(ksPath).exists()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("SHIATI_LIBRARY_VAULT_RELEASE_STORE_PASSWORD") ?: ""
                keyAlias = System.getenv("SHIATI_LIBRARY_VAULT_RELEASE_KEY_ALIAS") ?: "shiati-library-vault-release"
                keyPassword = System.getenv("SHIATI_LIBRARY_VAULT_RELEASE_STORE_PASSWORD") ?: ""
            }
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(libs.core.ktx)
    implementation(libs.appcompat)
    implementation(libs.material)
    implementation(libs.recyclerview)
}
