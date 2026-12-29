plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.tiagoventura.ndiaio"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tiagoventura.ndiaio"
        minSdk = 26
        targetSdk = 36
        versionCode = 3
        versionName = "0.3.0"
        // -Pold: versão antiga de propósito, para testar a atualização
        if (project.hasProperty("old")) { versionCode = 1; versionName = "0.0.9" }
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            // -Pemu: acrescenta x86_64 para correr no emulador
            if (project.hasProperty("emu")) abiFilters += "x86_64"
        }
    }

    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }

    // Chave de testes partilhada: garante que cada APK novo instala por cima do anterior.
    // Para publicar numa loja, usar uma chave privada própria.
    signingConfigs {
        create("beta") {
            storeFile = file("beta.keystore")
            storePassword = "ndiaio123"
            keyAlias = "beta"
            keyPassword = "ndiaio123"
        }
    }
    buildTypes {
        debug { signingConfig = signingConfigs.getByName("beta") }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("beta")
        }
    }
    packaging {
        jniLibs {
            // Só interessa a libndi.so do pacote devolay; a ponte JNI é a nossa.
            excludes += "**/libdevolay-natives.so"
            useLegacyPackaging = true
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    lint { abortOnError = false; checkReleaseBuilds = false }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    // Traz a libndi.so oficial do NDI SDK para Android (5.6.1)
    implementation("me.walkerknapp:devolay:2.1.1@aar")
}
