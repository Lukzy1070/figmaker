plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.figmaker.app"
    compileSdk = 34
    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "com.figmaker.app"
        minSdk = 24
        targetSdk = 34
        // sobe a cada build do GitHub Actions, para o Android aceitar como atualização
        val run = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionCode = run
        versionName = "1.0.$run"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // Assinatura fixa vinda dos GitHub Secrets (o workflow define essas variáveis).
    // Sem elas (build local), usa a chave debug padrão do Android.
    signingConfigs {
        val ksPath = System.getenv("KEYSTORE_PATH")
        if (ksPath != null) {
            getByName("debug") {
                storeFile = file(ksPath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.github.bumptech.glide:gifdecoder:4.16.0")
}
