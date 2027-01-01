import java.util.Properties
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.fastdrop.transfer"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.fastdrop.transfer"
        minSdk = 29
        targetSdk = 35
        versionCode = 16
        versionName = "1.3.2"
        testInstrumentationRunner = "com.fastdrop.transfer.DeviceSmokeRunner"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        create("release") {
            if (keystorePropsFile.isFile) {
                storeFile = keystoreProps.getProperty("storeFile")?.let { rootProject.file(it) }
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    testBuildType = providers.gradleProperty("deviceTestBuild").getOrElse("debug")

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
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            // Only ASN.1 is used. These unrelated provider data tables survive code shrinking.
            excludes += "/org/bouncycastle/pqc/crypto/picnic/lowmc*.bin.properties"
            excludes += "/META-INF/{AL2.0,LGPL2.1,versions/**,*.SF,*.RSA,*.DSA}"
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.bouncycastle:bcpkix-jdk18on:1.79")
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")

    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.window:window:1.5.0")

    implementation(platform("androidx.compose:compose-bom:2026.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")

    // QR Code generation (ZXing Core)
    implementation("com.google.zxing:core:3.5.3")

    // CameraX + ML Kit for instant QR code scanning
    implementation("androidx.camera:camera-core:1.4.2")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
}

val checkReleaseKey = tasks.register("checkReleaseKey") {
    doLast {
        check(keystorePropsFile.isFile && listOf("storeFile","storePassword","keyAlias","keyPassword")
            .all { !keystoreProps.getProperty(it).isNullOrBlank() }) { "项目内签名配置不完整" }
        val file = rootProject.file(keystoreProps.getProperty("storeFile"))
        check(file.isFile && file.canonicalFile == rootProject.file("keystore/release.jks").canonicalFile) {
            "请检查项目内的 keystore/release.jks"
        }
    }
}
tasks.matching { it.name == "preReleaseBuild" || it.name == "validateSigningRelease" }.configureEach {
    dependsOn(checkReleaseKey)
}

// The Windows worker's argument file uses a legacy code page. Pass an ASCII
// classpath JAR with URL-encoded entries, keeping normal outputs under app/build.
if (System.getProperty("os.name").startsWith("Windows") && projectDir.path.any { it.code > 127 }) {
    tasks.withType<Test>().configureEach {
        doFirst {
            val cp = classpath.files.joinToString(" ") { it.toURI().toASCIIString() }
            val jar = File.createTempFile("fastdrop-test-", ".jar")
            jar.deleteOnExit()
            val manifest = Manifest()
            manifest.mainAttributes.putValue("Manifest-Version", "1.0")
            manifest.mainAttributes.putValue("Class-Path", cp)
            JarOutputStream(jar.outputStream(), manifest).close()
            classpath = project.files(jar)
        }
    }
}
