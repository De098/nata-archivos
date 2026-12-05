plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.de098.archivos"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.de098.archivos"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    // F-Droid firma con su propia clave: aquí no hay firma ni nada personal
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
        }
    }

    // sin bloques de metadatos de dependencias en el APK (compilación reproducible)
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    // BouncyCastle y otras librerías traen archivos para Java de escritorio que en Android sobran y chocan entre sí
    packaging {
        resources.excludes += setOf(
            "META-INF/versions/**", "META-INF/*.md", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/DEPENDENCIES",
            "OSGI-INF/**", "META-INF/*.kotlin_module"
        )
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // smbj (Apache 2.0): cliente Samba (SMB 2.0.2, 2.1, 3.0, 3.0.2 y 3.1.1, con cifrado), en Java puro
    implementation("com.hierynomus:smbj:0.15.0")
    // dcerpc (BSD-3) de Rapid7: solo para pedir al servidor la lista de carpetas compartidas (NetShareEnum)
    implementation("com.rapid7.client:dcerpc:0.12.13") {
        exclude(group = "com.hierynomus", module = "smbj")
    }
    // BouncyCastle (MIT): las cifras de SMB (MD4 de NTLM, AES-CMAC, AES-GCM…) que Android no trae
    implementation("org.bouncycastle:bcprov-jdk18on:1.85.2")
}
