// build.gradle.kts
buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        // LiteRT-LM uses newer Kotlin metadata than the D8/R8 bundled with AGP.
        classpath("com.android.tools:r8:9.3.38")
        classpath("io.objectbox:objectbox-gradle-plugin:3.7.1")
    }
}
// 这里只声明插件的版本，apply false 表示不在根目录应用，但在子模块中可用
plugins {
    id("com.android.application") version "8.13.2" apply false
    id("com.android.library") version "8.13.2" apply false
    kotlin("android") version "2.3.20" apply false
    kotlin("multiplatform") version "2.3.20" apply false
    kotlin("plugin.compose") version "2.3.20" apply false
}
