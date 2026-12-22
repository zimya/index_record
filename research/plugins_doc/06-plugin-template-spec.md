# 06. 插件工程模板设计规范

为降低社区与官方拆分维护成本，配套建立一个独立的 GitHub Template 仓库（建议命名：`index-record-plugin-template`）。开发者点击 GitHub **Use this template** 或运行初始化脚本即可在 1 分钟内获得一个可编译、可测试、可自动发版并生成仓库索引条目的完整插件项目。

> **说明**：本文档仅定义模板仓库的蓝图与规范，当前设计阶段暂不创建实体工程代码。

---

## 1. 模板仓库目录结构

```text
index-record-plugin-template/
├── .github/
│   └── workflows/
│       ├── ci.yml                              # PR 校验：单测 + Manifest Schema 校验 + 权限审计
│       └── release.yml                         # 打 tag 自动签名构建 APK + 输出 repo-entry.json 片段
├── gradle/
│   ├── libs.versions.toml                      # 统一版本目录（AGP、Kotlin、LibXposed 102、Plugin SDK）
│   └── wrapper/
├── scripts/
│   └── init_plugin.py                          # 交互式脚手架：一键替换 pluginId / platformId / targetPkg / 包路径
├── app/
│   ├── build.gradle.kts                        # 插件 APK 构建脚本（单 universal APK / 可选 ABI splits）
│   ├── proguard-rules.pro                      # 仅保留自定义混淆规则（SDK 已自带 consumer-rules）
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml             # 无桌面图标 + PluginEntryService + <queries>
│       │   ├── assets/
│       │   │   └── plugin-manifest.json        # 平台元数据、类型策略、防盗链规则、设置项
│       │   ├── res/
│       │   │   ├── drawable/ic_plugin.xml      # 插件图标
│       │   │   └── values/strings.xml          # 应用名与 LSPosed 模块简介
│       │   ├── resources/META-INF/xposed/
│       │   │   ├── module.prop                 # minApiVersion=102, staticScope=true, exceptionMode=protective
│       │   │   ├── java_init.list              # 指向 SamplePluginModule
│       │   │   └── scope.list                  # 默认目标 App 包名列表
│       │   └── java/com/example/indexrecord/plugin/sample/
│       │       ├── hook/
│       │       │   ├── SamplePluginModule.java # 继承 BasePluginModule（纯 Java）
│       │       │   └── SamplePlatformHook.java # OkHttp 采集示例（纯 Java）
│       │       └── parser/
│       │           ├── SampleParserService.kt  # 继承 PluginParserService（独立进程解析）
│       │           └── SampleRecordMapper.kt   # 纯函数映射器（方便脱离 Android 做 JVM 单测）
│       └── test/
│           ├── resources/
│           │   └── sample_post_response.json   # 脱敏后的抓包测试样本
│           └── java/com/example/indexrecord/plugin/sample/
│               ├── ManifestContractTest.kt     # 校验 plugin-manifest.json 与 scope.list 一致性
│               ├── HookUrlFilterTest.kt        # URL 白名单过滤回归测试
│               └── SampleRecordMapperTest.kt   # 报文解析与标准记录契约校验测试
├── settings.gradle.kts
├── gradle.properties
├── LICENSE
└── README.md                                   # 开发者快速开始指南
```

---

## 2. 核心模板文件蓝图

### 2.1 `app/build.gradle.kts`

```kotlin
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.indexrecord.plugin.sample"
    compileSdk = 34

    defaultConfig {
        // 必须与 assets/plugin-manifest.json 中的 pluginId 完全一致
        applicationId = "com.example.indexrecord.plugin.sample"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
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
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // 现代 Xposed API 102（仅编译期依赖）
    compileOnly("io.github.libxposed:api:102.0.0")
    // 用于在插件自身进程查询本插件的 LSPosed 激活状态与作用域
    implementation("io.github.libxposed:service:102.0.0")

    // Index Record 官方插件 SDK
    implementation("com.melonhu.indexrecord:plugin-api:1.0.0")
    implementation("com.melonhu.indexrecord:plugin-hook-core:1.0.0")
    implementation("com.melonhu.indexrecord:plugin-parser-core:1.0.0")

    // 解析层按需引入（不进入 Hook 侧代码路径）
    implementation("com.google.code.gson:gson:2.10.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.melonhu.indexrecord:plugin-testing:1.0.0")
}
```

### 2.2 `app/src/main/AndroidManifest.xml`

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <!-- 原则：默认不声明任何权限（尤其是 INTERNET），确保纯本地隐私安全 -->

    <queries>
        <!-- 主 App 与本插件适配的目标 App 包名 -->
        <package android:name="com.melonhu.indexrecord" />
        <package android:name="com.example.targetapp" />
    </queries>

    <application
        android:allowBackup="false"
        android:icon="@drawable/ic_plugin"
        android:label="@string/plugin_name"
        android:description="@string/plugin_description">

        <!-- 不声明 LAUNCHER Activity，避免污染桌面 -->

        <!-- 供主 App 发现与按需绑定解析的入口服务 -->
        <service
            android:name=".parser.SampleParserService"
            android:exported="true"
            android:process=":parser">
            <intent-filter>
                <action android:name="com.melonhu.indexrecord.action.PLUGIN_SERVICE" />
            </intent-filter>
            <meta-data
                android:name="indexrecord.plugin.protocol_version"
                android:value="1" />
            <meta-data
                android:name="indexrecord.plugin.manifest"
                android:value="plugin-manifest.json" />
        </service>

        <!-- 兼容旧版模块管理器展示的静态元信息（现代 LibXposed 以 META-INF/xposed 为准） -->
        <meta-data android:name="xposedmodule" android:value="true" />
        <meta-data android:name="xposedminversion" android:value="102" />
        <meta-data android:name="xposeddescription" android:value="@string/plugin_description" />
    </application>
</manifest>
```

### 2.3 `META-INF/xposed/` 配置文件

- **`module.prop`**：
  ```properties
  minApiVersion=102
  targetApiVersion=102
  staticScope=true
  exceptionMode=protective
  ```
- **`java_init.list`**：
  ```text
  com.example.indexrecord.plugin.sample.hook.SamplePluginModule
  ```
- **`scope.list`**：
  ```text
  com.example.targetapp
  ```

### 2.4 `SamplePluginModule.java`（Hook 入口骨架）

```java
package com.example.indexrecord.plugin.sample.hook;

import com.melonhu.indexrecord.plugin.hook.BasePluginModule;
import com.melonhu.indexrecord.plugin.hook.PlatformHook;

public final class SamplePluginModule extends BasePluginModule {
    public static final String PLUGIN_ID = "com.example.indexrecord.plugin.sample";

    @Override
    protected String getPluginId() {
        return PLUGIN_ID;
    }

    @Override
    protected PlatformHook resolveHook(String packageName) {
        if (SamplePlatformHook.TARGET_PKG.equals(packageName)) {
            return new SamplePlatformHook();
        }
        return null; // 未匹配包名时 BasePluginModule 自动调用 detach()
    }
}
```

### 2.5 `ManifestContractTest.kt`（模板内置契约单测）

```kotlin
package com.example.indexrecord.plugin.sample

import com.melonhu.indexrecord.plugin.testing.ManifestContractVerifier
import org.junit.Test
import java.io.File

class ManifestContractTest {
    @Test
    fun `manifest matches schema, applicationId and xposed scope`() {
        ManifestContractVerifier.verify(
            manifestFile = File("src/main/assets/plugin-manifest.json"),
            xposedScopeFile = File("src/main/resources/META-INF/xposed/scope.list"),
            expectedPluginId = "com.example.indexrecord.plugin.sample"
        )
    }
}
```

---

## 3. 脚手架脚本与 CI/CD 蓝图

### 3.1 `scripts/init_plugin.py`（初始化向导）
开发者克隆模板仓库后运行 `python3 scripts/init_plugin.py`，交互输入：
1. 插件 ID（如 `com.alice.indexrecord.plugin.lofter`）
2. 平台 ID 与展示名（如 `lofter` / `LOFTER`）
3. 品牌主色（如 `#2EC2A4`）
4. 目标 App 包名列表（如 `com.lofter.android`）
5. 作者名与仓库地址

脚本自动完成：
- 重命名 Java/Kotlin 包目录与 `package` 声明；
- 同步更新 `build.gradle.kts`、`AndroidManifest.xml`、`META-INF/xposed/java_init.list`、`scope.list` 与 `plugin-manifest.json`；
- 自动删除自身初始化脚手架占位数据并提示运行 `./gradlew testDebugUnitTest` 验证。

### 3.2 GitHub Actions 工作流（`ci.yml` & `release.yml`）
- **`ci.yml`（每次 Push / PR）**：
  1. 运行 `./gradlew testDebugUnitTest assembleDebug`；
  2. 执行静态权限审计脚本：检查构建出的 APK `aapt2 dump permissions`，若意外引入 `android.permission.INTERNET` 等权限则发出明确 Warning/Fail（需显式白名单豁免）；
  3. 校验 `plugin-manifest.json` 合法性及与 `scope.list` 一致性。
- **`release.yml`（推送 `v*` Tag 时）**：
  1. 使用 GitHub Secrets 中的 Keystore 构建并签名 Release APK；
  2. 自动计算 APK `sha256`、文件大小与签名证书 `signingCertSha256`；
  3. 创建 GitHub Release 并附带自动生成的 `repo-entry.json` 片段，开发者可直接拷贝提交到官方/自建插件仓库的 `index.json` 中。

---

## 4. 模板衍生变体（面向复杂场景）

除上述标准纯 Java/Kotlin OkHttp 模板外，建议在模板仓库的 `examples/` 分支或子目录文档中提供两类进阶参考模板：
1. **内存对象直出模板（Canonical Direct Emit）**：展示如何在无干净原始 HTTP 响应时，Hook 目标 App 业务层回调直接构造标准信封并调用 `enqueueCanonical()`（参考现网 `BilibiliHook` 模式）。
2. **Native Hook 模板（NDK / C++）**：预置 `Android.mk` / `CMakeLists.txt`、`abiFilters("arm64-v8a")` 与 `META-INF/xposed/native_init.list`，用于 Flutter / BoringSSL / Cronet 等需要原生层挂钩的目标 App（参考现网 `PiliPlusHook` 模式）。
