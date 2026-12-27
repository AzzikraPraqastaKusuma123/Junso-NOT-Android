import java.net.URI
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) {
        file.inputStream().use { load(it) }
    }
}

fun signingProp(name: String): String {
    return project.findProperty(name)?.toString()
        ?: System.getenv(name)
        ?: keystoreProps.getProperty(name)
        ?: ""
}

android {
    namespace = "id.junso.notapp"
    compileSdk = 36

    defaultConfig {
        applicationId = "id.junso.notapp"
        minSdk = 24
        targetSdk = 36
        versionCode = 19
        versionName = "1.3.2"
        buildConfigField("String", "BASE_URL", "\"https://crm.junso.id\"")
        buildConfigField("String", "BASE_HOST", "\"crm.junso.id\"")
        buildConfigField("String", "BASE_SCHEME", "\"https\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            val ksFile = rootProject.file("keystore/junso-release.jks")
            storeFile = ksFile
            storePassword = signingProp("JUNSO_STORE_PASS")
            keyAlias = signingProp("JUNSO_KEY_ALIAS").ifBlank { "junso" }
            keyPassword = signingProp("JUNSO_KEY_PASS")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            // Aplikasi uji "CRM Junso Lokal": membuka website lokal lewat Wi-Fi yang sama.
            // Ganti alamatnya dengan: gradlew assembleDebug -PjunsoLocalUrl=http://IP:PORT
            val localUrl = (project.findProperty("junsoLocalUrl") as String?)
                ?.trim()?.trimEnd('/')
                ?: "http://192.168.0.159:8010"
            val localUri = URI(localUrl)
            buildConfigField("String", "BASE_URL", "\"$localUrl\"")
            buildConfigField("String", "BASE_HOST", "\"${localUri.host}\"")
            buildConfigField("String", "BASE_SCHEME", "\"${localUri.scheme}\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.core:core-splashscreen:1.2.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.activity:activity-ktx:1.13.1")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("androidx.webkit:webkit:1.18.0")
}
