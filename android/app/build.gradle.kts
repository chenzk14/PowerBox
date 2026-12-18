import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    // Flutter 3.50.3 迁移器默认写入 android.builtInKotlin=false（兼容旧插件），
    // 因此 app 仍需应用 kotlin-android 插件；待所有插件支持内置 Kotlin 后再移除
    // 原注释：AGP 9.3.1 默认启用 AGP 内置 Kotlin 支持，不再单独应用 kotlin-android
    // id("kotlin-android")
    id("kotlin-android")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

// 正式签名信息放在 android/key.properties（已被 .gitignore 忽略，不要提交）
val keystorePropertiesFile = rootProject.file("key.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    FileInputStream(keystorePropertiesFile).use { keystoreProperties.load(it) }
}

android {
    namespace = "com.powerbox.app"
    compileSdk = flutter.compileSdkVersion
    //ndkVersion = flutter.ndkVersion
    // Flutter 3.50.3 及新版 Android 插件要求 NDK 28.2.13676358；
    // 原 NDK 27 在 AAR metadata 校验时提示不一致，故升级（NDK 向下兼容）
    // ndkVersion = "27.0.12077973"
    ndkVersion = "28.2.13676358"

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
                storeFile = file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Kotlin 的 jvmTarget 已迁移到顶层的 kotlin.compilerOptions（AGP 9 / KGP 2.4）
    // kotlinOptions {
    //     jvmTarget = JavaVersion.VERSION_11.toString()
    // }

    defaultConfig {
        // TODO: Specify your own unique Application ID (https://developer.android.com/studio/build/application-id.html).
        applicationId = "com.powerbox.app"
        // You can update the following values to match your application needs.
        // For more information, see: https://flutter.dev/to/review-gradle-config.
        minSdk = flutter.minSdkVersion
        targetSdk = flutter.targetSdkVersion
        versionCode = flutter.versionCode
        versionName = flutter.versionName
    }

    buildTypes {
        release {
            // TODO: Add your own signing config for the release build.
            // 有 key.properties 时使用正式签名；缺失时回退 debug，保证 flutter run --release 仍可用
            signingConfig = if (keystorePropertiesFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            // 启用代码混淆和压缩
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Windows 下 extractReleaseNativeSymbolTables 可能因文件被占用而失败，
            // 关闭原生调试符号提取（不影响 APK 运行与功能）
            ndk {
                debugSymbolLevel = "NONE"
            }
        }
    }
}

// 使用 AGP 9 内置 Kotlin 的 compilerOptions DSL 设置 jvmTarget
kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}
