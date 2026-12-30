import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * 签名信息一律从 local.properties（不入库）读，绝不写死在这里。
 * 需要发布时在 local.properties 里加：
 *
 *   sign.storeFile=D:/path/to/your.jks
 *   sign.storePassword=******
 *   sign.keyAlias=******
 *   sign.keyPassword=******
 *
 * 没配也能构建：release 会产出一个未签名 APK，debug 用 AGP 默认的调试签名。
 */
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

fun prop(key: String): String? = localProps.getProperty(key)?.takeIf { it.isNotBlank() }

val signStore = prop("sign.storeFile")
val canSign = signStore != null && rootProject.file(signStore).exists()

android {
    namespace = "com.gomoku.assist"
    compileSdk = 33

    defaultConfig {
        applicationId = "com.gomoku.assist"
        minSdk = 24
        targetSdk = 33
        versionCode = 82
        versionName = "1.8.12"
        // Rapfi 只有 arm64-v8a 一份 librapfi.so；32 位机器能装、能用识别，
        // 但引擎会报「APK 内没有 librapfi.so」。
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // 只有 local.properties 里给了密钥才建这个 config，否则 release 不签名
    if (canSign) {
        signingConfigs {
            create("rel") {
                storeFile = rootProject.file(signStore!!)
                storePassword = prop("sign.storePassword")
                keyAlias = prop("sign.keyAlias")
                keyPassword = prop("sign.keyPassword")
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (canSign) signingConfig = signingConfigs.getByName("rel")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        // 关于页的版本号直接读 BuildConfig.VERSION_NAME，避免和 build.gradle.kts 两处手改
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/DEPENDENCIES")
        // Rapfi 引擎以 librapfi.so 的形式放在 jniLibs 里，本质是可执行文件：
        // 必须让 AGP 真的把它解压到 nativeLibraryDir（否则没法 spawn），也不能 strip 掉。
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/librapfi.so"
        }
    }
}

dependencies {
    implementation("org.opencv:opencv:4.10.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
}
