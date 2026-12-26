import java.util.Properties
import java.util.concurrent.TimeUnit

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("io.objectbox")
    kotlin("kapt")
}

fun getGitCommitCount(): Int {
    return try {
        val process = ProcessBuilder("git", "rev-list", "--count", "HEAD")
            .directory(project.rootDir)
            .redirectOutput(ProcessBuilder.Redirect.PIPE)
            .redirectError(ProcessBuilder.Redirect.PIPE)
            .start()
        val completed = process.waitFor(5, TimeUnit.SECONDS)
        if (completed && process.exitValue() == 0) {
            process.inputStream.bufferedReader().readText().trim().toIntOrNull() ?: 1
        } else {
            1
        }
    } catch (_: Exception) {
        1
    }
}

kapt {
    correctErrorTypes = true
}

android {
    namespace = "com.melonhu.indexrecord"
    compileSdk = 36
    androidResources {
        noCompress += "onnx"
        localeFilters += setOf("zh", "zh-rCN", "zh-rTW", "zh-rHK", "en")
    }
    // Keep JNI fixes and ABI coverage in sync with the packaged binaries.
    ndkVersion = "28.2.13676358"
    sourceSets["main"].jniLibs.setSrcDirs(emptyList<String>())
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    defaultConfig {
        applicationId = "com.melonhu.indexrecord"
        minSdk = 26
        targetSdk = 34
        versionCode = getGitCommitCount()
        versionName = "0.12.0"
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // 【修复1】使用新版 API 解决 pickFirst 弃用警告
        jniLibs {
            pickFirsts.add("lib/**/libobjectbox-jni.so")
            useLegacyPackaging = true
        }
    }

    signingConfigs {
        val localProps = Properties().apply {
            val file = rootProject.file("local.properties")
            if (file.exists()) file.inputStream().use { load(it) }
        }
        val releaseStorePath = System.getenv("SIGNING_KEYSTORE_PATH")
            ?: localProps.getProperty("signing.storeFile")
        val releaseStorePassword = System.getenv("SIGNING_STORE_PASSWORD")
            ?: localProps.getProperty("signing.storePassword")
        val releaseKeyAlias = System.getenv("SIGNING_KEY_ALIAS")
            ?: localProps.getProperty("signing.keyAlias")
        val releaseKeyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            ?: localProps.getProperty("signing.keyPassword")

        if (!releaseStorePath.isNullOrBlank() &&
            !releaseStorePassword.isNullOrBlank() &&
            !releaseKeyAlias.isNullOrBlank() &&
            !releaseKeyPassword.isNullOrBlank()
        ) {
            create("release") {
                storeFile = rootProject.file(releaseStorePath)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")

    // Android Core
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.activity:activity-compose:1.9.0")

    // Compose
    val composeBom = platform("androidx.compose:compose-bom:2025.12.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3:1.5.0-alpha08")
    implementation("androidx.compose.material:material-icons-extended")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.7.6")

    // Gson
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("org.brotli:dec:0.1.2")

    // Markdown & Syntax & Math
    implementation("dev.snipme:highlights:1.1.0")
    implementation("io.github.erweixin:ratex-android:0.1.8")
    implementation("org.commonmark:commonmark:0.24.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.24.0")
    implementation("org.commonmark:commonmark-ext-autolink:0.24.0")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.24.0")
    implementation("org.commonmark:commonmark-ext-footnotes:0.24.0")

    // 使用应用内 MP4 extractor，避免系统 VideoView 无法解析部分 𝕏 GIF。
    implementation("androidx.media3:media3-exoplayer:1.3.1")


    implementation("io.coil-kt:coil-compose:2.6.0")
    implementation("io.coil-kt:coil-gif:2.6.0")
    implementation("androidx.palette:palette-ktx:1.0.0")

    // ObjectBox Browser
    debugImplementation("io.objectbox:objectbox-android-objectbrowser:3.7.1")

    testImplementation("junit:junit:4.13.2")
    // Exercise the exact Java projection used inside Reddit's hooked process (Android supplies org.json).
    testImplementation("org.json:json:20240303")
    testImplementation("androidx.sqlite:sqlite-bundled-jvm:2.7.1")

    // Search: SQLite FTS5 (bundled SQLite with FTS5 enabled), LiteRT-LM EmbeddingGemma 2, ML Kit OCR
    implementation("androidx.sqlite:sqlite:2.7.1")
    implementation("androidx.sqlite:sqlite-bundled:2.7.1")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.23.2")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.1")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
}

// 【修复2】解决 Configuration not found 问题
// 使用 afterEvaluate 确保在 Android 插件创建完配置后再执行排除逻辑
project.afterEvaluate {
    // 只有在 debug 模式下才排除 objectbox-android (因为 objectbrowser 自带了)
    // 防止类重复冲突
    configurations.findByName("debugRuntimeClasspath")?.exclude(group = "io.objectbox", module = "objectbox-android")

}

// Exercise the production JNI bridge and ObjectBox transactions against temporary host databases.
val hostOs = System.getProperty("os.name")
if (hostOs.startsWith("Mac") || hostOs.startsWith("Linux")) {
    val mac = hostOs.startsWith("Mac")
    val hostLibs = layout.buildDirectory.dir("native-tests")
    val compileHostIndex = tasks.register<Exec>("compileHostIndex") {
        val output = hostLibs.get().file(System.mapLibraryName("usearch_jni")).asFile
        val jni = File(System.getProperty("java.home"), "include")
        inputs.dir("src/main/cpp")
        inputs.dir("src/test/native")
        outputs.file(output)
        doFirst { output.parentFile.mkdirs() }
        commandLine(
            if (mac) "clang++" else "g++", "-std=c++17", "-O2", "-fPIC",
            if (mac) "-dynamiclib" else "-shared",
            "-Isrc/test/native", "-I$jni", "-I$jni/${if (mac) "darwin" else "linux"}",
            "-Isrc/main/cpp/third_party", "src/main/cpp/usearch_jni.cpp", "-o", output.absolutePath
        )
    }
    android.sourceSets["test"].java.srcDir("src/desktopTest/java")
    dependencies {
        testRuntimeOnly("io.objectbox:objectbox-${if (mac) "macos" else "linux"}:3.7.1")
    }
    tasks.withType<Test>().configureEach {
        dependsOn(compileHostIndex)
        systemProperty("java.library.path", hostLibs.get().asFile.path)
    }
}
