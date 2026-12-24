# 05. 插件开发文档（草案规范）

> 本文档面向希望为 **小茵记录（Index Record）** 适配新平台、第三方客户端或自定义抓取规则的开发者。你无需修改主 App 源码，只需基于官方模板构建一个轻量级的独立插件 APK，即可接入小茵记录的完整数据汇总、历史快照、Diff 对比、混合搜索（FTS5 + 语义向量 + OCR）与统计可视化体系。

---

## 1. 工作原理与核心约定

开发前请先理解数据流的两段式分工：

```text
[目标 App 进程] ──(1. LSPosed Hook 极简采集)──▶ cache/index_record_queue/<pluginId>/
                                                        │
                                          (2. 主 App 拉取：广播/Binder 或 Root 直拉)
                                                        ▼
[插件独立进程]  ◀──(3. AIDL parseBatch)── [主 App DataProcessor]
      │
      └──(4. 返回标准 PluginRecord)──▶ [主 App 入库 / 快照 / 索引 / 展示]
```

**五大黄金开发约定**：
1. **Hook 侧保持极简纯 Java**：运行在目标 App 进程中的 Hook 类**不要**依赖 Gson、Jsoup、Kotlin 协程或重型解析逻辑，只负责匹配目标 URL、读取原始字节并调用 `client.enqueue(...)`（开源 App 原生适配可在应用内直接构造标准信封 `CANONICAL_DIRECT` 提交）。
2. **落盘即就绪（Commit-Ready）**：不要依赖宿主侧 `beforeSync` / `payloadFilter` 对数据做二次清洗，以保证 100% 兼容 Root 模式直拉。过滤和去广逻辑请放在落盘前或 Parser 阶段。
3. **无网与最小权限**：独立插件 APK **不要**声明 `INTERNET` 或任何高危权限；主 App 会对插件权限做静态审计并向用户警示（`integrationMode = "NATIVE_HOST_APP"` 的原生宿主应用除外）。
4. **严格命名空间**：你的 `pluginId` 必须等于 APK 的 `applicationId`；所有输出记录的 `platformId` 必须以 `<platformId>_` 为前缀（如 `mastodon_post_12345`）。
5. **显式正文格式**：每条记录必须明确指定 `contentFormat` 为 `plain_text` / `html` / `markdown` / `markdown_math` 之一，不可留空或自创格式名。

---

## 2. 开发环境准备

- **JDK**：Java 17
- **Android SDK**：`compileSdk = 34`，`minSdk = 26`，`targetSdk = 34`
- **调试设备**：已安装 LSPosed（支持 LibXposed API 102，如 LSPosed Next / JingMatrix Vector）与小茵记录主 App（Debug/Release 均可）的 Android 设备（建议已 Root 便于通过 `adb shell su` 检查私有缓存队列）
- **工程起点**：直接从官方模板仓库 `index-record-plugin-template` 创建项目（详见 [06-plugin-template-spec.md](./06-plugin-template-spec.md)）。

---

## 3. 第一步：编写 `plugin-manifest.json`

在 `app/src/main/assets/plugin-manifest.json` 中声明你的插件元信息，主 App 将据此自动完成 UI 展示、筛选、统计、防盗链和配置页渲染。

关键字段检查清单：
- `pluginId`：与 `build.gradle.kts` 中的 `applicationId` 完全一致（建议格式：`com.<yourname>.indexrecord.plugin.<platform>`）。
- `capabilities.pipelineMode`：
  - 普通抓包解析选 `"RAW_AND_PARSER"`（推荐）；
  - 仅能 Hook 内存对象的 App 选 `"CANONICAL_DIRECT"`；
  - 两者混用选 `"HYBRID"`。
- `capabilities.rootPullSupported`：默认 `true`；仅当你的插件无法落盘、必须唤醒宿主进程才设为 `false`。
- `platforms[].recordTypes`：
  - 必须显式区分 `role: "PRIMARY"`（主内容，默认显示在首页与统计中）和 `role: "SECONDARY"`（回复/评论/楼层，默认在搜索、显式筛选和详情回复区显示）。
  - 选择合适的详情布局模板 `layoutTemplate`：
    - `standard`：通用文章/动态/帖子/评论（90% 平台直接选此项）
    - `qa_question`：问答类问题集合页（配合回答的 `ANSWER_TO_QUESTION` 关系）
    - `subject_collection`：书影音条目集合页（配合评价的 `BELONGS_TO_SUBJECT` 关系）
    - `forum_thread`：论坛楼层贴吧式布局（配合楼层的 `FLOOR_IN_THREAD` 关系）
- `platforms[].imageRules`：若目标平台图片存在防盗链（403）或返回明文 `http://` 链接，在此静态声明 `hostSuffix`、`Referer`、`User-Agent` 或 `upgradeHttps: true`。
- `settings`：若平台区分「仅记录阅读（READ）」与「记录推送流（PUSH）」，在此声明 `record_mode` 枚举项，主 App 会自动在「记录设置」和「插件详情」渲染下拉框，并在解析时把用户选择值传入你的 Parser。

> 别忘了同步更新 `src/main/resources/META-INF/xposed/scope.list`，确保其中包含所有 `targetPackages`！

---

## 4. 第二步：开发 LSPosed Hook（采集层）

插件继承 SDK 提供的 `BasePluginModule`（封装了 LibXposed API 102 与 `HookContext` 初始化），无需手写样板代码。

### 4.1 典型 OkHttp 响应采集（轨道 1）

```java
package com.example.indexrecord.plugin.sample.hook;

import com.melonhu.indexrecord.hook.HookContext;
import com.melonhu.indexrecord.hook.OkHttpHookHelper;
import com.melonhu.indexrecord.hook.PlatformHook;
import com.melonhu.indexrecord.sync.HookCaptureClient;

public final class SamplePlatformHook implements PlatformHook {
    public static final String TARGET_PKG = "com.example.targetapp";

    @Override
    public void init(HookContext context, ClassLoader classLoader) {
        if (!TARGET_PKG.equals(context.getPackageName())) return;
        // 仅在主进程安装 Hook，避免推流/推送子进程重复注入
        if (!TARGET_PKG.equals(context.getProcessName())) return;

        context.onApplicationAttach(appContext -> {
            new OkHttpHookHelper().setupOkHttpHook(
                context,
                appContext.getClassLoader(),
                "SampleInterceptor",
                SamplePlatformHook::isTargetUrl,
                4 * 1024 * 1024,
                (url, contentType, bodyBytes, response) -> {
                    HookCaptureClient client = context.getCaptureClient();
                    if (client == null) return;
                    if (bodyBytes == null || bodyBytes.length == 0) {
                        client.countRejectedEmptyBody();
                        return;
                    }
                    try {
                        // 落盘到 cache/index_record_queue/<pluginId>/
                        client.enqueue(
                            url,
                            bodyBytes,
                            contentType != null ? contentType : "application/json",
                            TARGET_PKG,
                            System.currentTimeMillis()
                        );
                    } catch (Exception e) {
                        context.log("Failed to enqueue capture", e);
                    }
                }
            );
        });
    }

    public static boolean isTargetUrl(String url) {
        return url != null && (
            url.startsWith("https://api.example.com/v1/posts/") ||
            url.startsWith("https://api.example.com/v1/comments/")
        );
    }
}
```

### 4.2 内存对象直出模式（轨道 2，可选）

如果目标 App 使用强私有加密，只有反序列化后的业务对象可读，可直接在 Hook 中构造标准信封 JSON 并调用：

```java
client.enqueueCanonical(
    sourceUrl,
    canonicalEnvelopeJson.getBytes(StandardCharsets.UTF_8),
    TARGET_PKG,
    System.currentTimeMillis()
);
```
其中 `enqueueCanonical` 会自动将 `contentType` 标记为 `application/vnd.indexrecord.canonical+json;version=1`，主 App 拉取后直接校验入库，跳过 AIDL 解析过程。

### 4.3 Hook 开发注意事项
- **绝不阻塞主线程/网络线程**：使用 `context.getExecutor()` 异步落盘（`OkHttpHookHelper` 已内置异步回调）。
- **绝不吞掉原 App 响应体**：优先使用 OkHttp `peekBody` 或拷贝字节重建 `ResponseBody`，确保目标 App 正常渲染无崩溃。
- **做好计数埋点**：命中白名单调用 `countHit()`，内容类型不符调用 `countRejectedContentType()`，空响应调用 `countRejectedEmptyBody()`，这样用户可在主 App 诊断中心清晰看到采集漏斗。
- **Native Hook**：若目标 App 基于 Flutter/自研网络库需要 `.so` 桥接，请将编译好的 `.so` 放入 `src/main/jniLibs/arm64-v8a/`，并在 `META-INF/xposed/native_init.list` 或 `System.load(new File(xposed.getModuleApplicationInfo().nativeLibraryDir, "libxxx.so").getAbsolutePath())` 中按 ABI 加载，在发布索引中区分 ABI 包。

---

## 5. 第三步：开发解析服务（Parser 层）

在插件中继承 `PluginParserService`，实现纯函数式（不依赖 `Service.getBaseContext()`）的 `parseItem(item, ctx)`：

```kotlin
package com.example.indexrecord.plugin.sample.parser

import com.google.gson.JsonParser
import com.melonhu.indexrecord.plugin.api.ContentFormat
import com.melonhu.indexrecord.plugin.api.PluginItemResultDto
import com.melonhu.indexrecord.plugin.api.PluginRecordDto
import com.melonhu.indexrecord.plugin.api.StandardMetadataDto
import com.melonhu.indexrecord.plugin.parser.ParseContext
import com.melonhu.indexrecord.plugin.parser.PluginParserService
import com.melonhu.indexrecord.plugin.parser.RawCaptureItem

class SampleParserService : PluginParserService() {

    override fun parseItem(item: RawCaptureItem, ctx: ParseContext): PluginItemResultDto {
        // 1. 读取用户在主 App 设置的插件配置（例如 READ / PUSH）
        val mode = ctx.settings["record_mode"] ?: "READ"
        if (mode == "READ" && item.cleanUrl.contains("/timeline")) {
            return PluginItemResultDto.ignored(item.rawId, "Disabled by READ mode")
        }

        // 2. 解析原始报文（二进制协议可直接读取 item.payloadBytes）
        val root = runCatching {
            JsonParser.parseString(item.payloadUtf8()).asJsonObject
        }.getOrElse { e ->
            return PluginItemResultDto.failure(item.rawId, "json.parse", e.message ?: "Invalid JSON")
        }

        // 3. 构造标准 PluginRecordDto
        val postId = root.get("id")?.asString?.takeIf { it.isNotBlank() }
            ?: return PluginItemResultDto.ignored(item.rawId, "Missing post id")

        val record = PluginRecordDto(
            platform = "sample",
            recordType = "post",
            sourceApp = item.hostApp,
            platformId = "sample_post_$postId",
            title = root.get("title")?.asString.orEmpty(),
            content = root.get("body_md")?.asString.orEmpty(),
            contentFormat = ContentFormat.MARKDOWN.storageValue,
            authorId = root.get("author_id")?.asString.orEmpty(),
            authorName = root.get("author_name")?.asString.orEmpty(),
            authorAvatar = root.get("author_avatar")?.asString.orEmpty(),
            sourceUrl = "https://example.com/p/$postId",
            publishTime = root.get("created_at_ms")?.asLong ?: 0L,
            captureTime = item.timestamp,
            stdMetadata = StandardMetadataDto(
                likeCount = root.get("likes")?.asLong,
                replyCount = root.get("replies")?.asLong,
                viewCount = root.get("views")?.asLong,
                ipLocation = root.get("ip_region")?.asString
            )
        )

        return PluginItemResultDto.success(item.rawId, listOf(record))
    }
}
```

### 5.1 `PluginParseResult` 返回语义（必须严格遵守）

| 返回类型 | 主 App 行为 | 典型场景 |
|---|---|---|
| `success(records, patches)` | 写入记录与补丁，**删除**对应 `RawData` | 正常解析（包括接口合法返回的空列表） |
| `ignored(reason)` | 不写记录，**删除**对应 `RawData` | 当前记录模式主动跳过、广告响应、无业务价值心跳 |
| `partial(records, diagnostics)` | 写入有效记录，**保留** `RawData` 供后续重试与诊断 | 一批 20 条中 19 条成功、1 条字段异常 |
| `failure(stage, message)` | 不写记录，**保留** `RawData` 并计入诊断失败次数 | 报文格式突变、JSON 损坏、解析异常 |

### 5.2 评论树与父子关系映射指南

要让评论自动挂接到主帖详情页并正确渲染嵌套回复树，只需填对 4 个字段：
1. `recordType = "comment"`（需在 Manifest 中声明为 `SECONDARY`）
2. `relationKind = RelationKind.REPLY_TO`
3. `parentId` = 直接回复的目标 ID（一级评论指向主帖 `sample_post_123`，二级回复指向父评论 `sample_comment_456`）
4. `rootId` = 所属顶层主帖 ID（`sample_post_123`）。即使中间某条父评论未被抓到，主 App 也会依据 `rootId` 索引将断链回复归属到正确主帖下，绝不丢失或错挂！

### 5.3 四大通用详情原型与声明式能力适配指南

主 App 的全部展示、路由、首页分组与持久化合并均由插件 Manifest 与 `_std` 声明驱动，无需改动主 App 一行代码即可复刻官方插件级别的富交互体验：

| 通用原型 / 能力 | Manifest 声明 | Parser 输出字段 |
|---|---|---|
| **条目集合页** (`SUBJECT_COLLECTION`)<br/>适用于书/影/音/游/商品/课程 | `recordTypes` 中目标类型设 `layoutTemplate = "subject_collection"`；平台级声明 `relatedFilterTabs`（如短评/长评/讨论） | 主条目填充 `stdMetadata.subject`（`title`、`subtypeLabel`、`ratingLabel`/`ratingBadge`/`ratingValue`/`ratingCount`、`coverUrl`、`accentColor`、`genres`、`honors`、`infoRows`）与 `mergePolicy = MERGE_EXTRA_NON_EMPTY`；关联评价设 `relationKind = BELONGS_TO_SUBJECT`、`parentId` 指向主条目，并可选填充 `stdMetadata.refTarget` 与 `starRating` |
| **问答集合页** (`QA_QUESTION`)<br/>适用于问题 + 多回答索引 | 问题类型设 `layoutTemplate = "qa_question"` | 问题记录填充 `stdMetadata.qa`（`excerpt`、`topics`、`answerRefs`，每项带 `targetPlatformId`）；列表辅助帧设 `mergePolicy = NO_SNAPSHOT_AUXILIARY`，并可通过 `patches` 回绑未关联问题的已缓存回答；回答记录设 `relationKind = ANSWER_TO_QUESTION` |
| **论坛楼层页** (`FORUM_THREAD`)<br/>适用于主帖 + 楼层 + 楼中楼 | 主帖、楼层、楼中楼全部类型均设 `layoutTemplate = "forum_thread"` | 填充 `rootId`、`stdMetadata.forumName`/`forumSuffix`/`floorNumber`/`subFloorNumber`/`threadTitle`/`replyToName`/`replyToId`；楼层设 `relationKind = FLOOR_IN_THREAD`，楼中楼设 `relationKind = REPLY_TO` |
| **首页连续折叠分组卡** | 在子内容类型上设 `homeGroupKind = "ANSWERS"` 或 `"COLLECTION_ITEMS"` | 填充对应 `relationKind`（`ANSWER_TO_QUESTION` / `BELONGS_TO_SUBJECT`）以及 `stdMetadata.groupTitle`、`groupTypeLabel` |
| **自定义列表徽章配色** | 平台级声明 `badgeBgColor`、`badgeTextColor`（如 `"#000000"` / `"#FFFFFF"`） | 无需额外 Parser 字段，首页与搜索结果卡片自动生效 |
| **延迟阅读归因与合并策略** | 若需要区分“仅记录阅读 / 记录推送流”，在 `settings` 声明 `record_mode` | 通过 `mergePolicy`（`PREFER_LONGER_BODY` / `PRESERVE_FULL_BODY` / `MERGE_EXTRA_NON_EMPTY` / `NO_SNAPSHOT_AUXILIARY`）与 `bodyComplete` 声明合并规则；延迟访问平台设 `visitMode = DEFERRED_CORRELATE` 并输出 `PluginReadVisitDto(platform, postId, token, captureTime)` |

---

## 5.5 开源 App 原生适配指南（无需 LSPosed）

如果你是某个开源客户端 App（如第三方知乎、B站、RSS、论坛客户端）的维护者或贡献者，希望通过 PR 直接让该 App 原生支持 **小茵记录**，用户无需 Root、无需安装 LSPosed 即可自动记录浏览历史，只需完成以下 4 步：

1. **编写 `assets/plugin-manifest.json`**：
   - 将 `capabilities.integrationMode` 设为 `"NATIVE_HOST_APP"`；
   - 将 `capabilities.pipelineMode` 设为 `"CANONICAL_DIRECT"`（推荐：应用内直接构造标准记录信封写入队列，无需主 App 反向绑定解析进程，也不受国产 ROM 后台自启动限制）；
   - 确保 `pluginId` 与开源 App 自身的 `applicationId` 一致，且 `platforms[].targetPackages` **仅填写自身包名**。
   ```json
   {
     "schemaVersion": 1,
     "pluginId": "com.example.opensourceapp",
     "name": "Example 客户端（原生适配）",
     "protocolVersion": 1,
     "capabilities": {
       "integrationMode": "NATIVE_HOST_APP",
       "pipelineMode": "CANONICAL_DIRECT",
       "rootPullSupported": true
     },
     "platforms": [
       {
         "platformId": "example",
         "displayName": "Example",
         "defaultPackage": "com.example.opensourceapp",
         "targetPackages": [
           { "packageName": "com.example.opensourceapp", "label": "Example 客户端" }
         ],
         "recordTypes": [
           { "type": "post", "label": "帖子", "role": "PRIMARY", "supportsLocalReplies": true, "layoutTemplate": "standard" }
         ]
       }
     ]
   }
   ```
2. **在 `AndroidManifest.xml` 中注册发现服务与包可见性**：
   - **不需要**添加 `META-INF/xposed/` 或引入 `libxposed` 依赖；
   - 仅声明 `<queries><package android:name="com.melonhu.indexrecord" /></queries>` 与一个轻量 `Service`：
   ```xml
   <service
       android:name=".indexrecord.IndexRecordBridgeService"
       android:exported="true">
       <intent-filter>
           <action android:name="com.melonhu.indexrecord.action.PLUGIN_SERVICE" />
       </intent-filter>
       <meta-data android:name="indexrecord.plugin.protocol_version" android:value="1" />
       <meta-data android:name="indexrecord.plugin.manifest" android:value="plugin-manifest.json" />
   </service>
   ```
   - 如应用内提供了「开启小茵记录同步」用户开关，可在 `IPluginParserService.getRuntimeStatus()` 中返回 `Bundle`：`native_active = <开关状态>`、`lsposed_framework = "<应用展示名>"`；若无开关，返回 `null` 或不绑定即可，主 App 默认视其为已激活。
3. **在用户浏览内容时直出标准记录并响应同步**：
   - 浏览发生时，将 `PluginItemResultDto`（含 `PluginRecordDto`）序列化写入 `cache/index_record_queue/<applicationId>/`（`contentType = "application/vnd.indexrecord.canonical+json;version=1"`），并注册接收 `com.melonhu.indexrecord.ACTION_SYNC` 广播（收到 `sync_binder` 后通过 Binder PFD 或 `content://com.melonhu.indexrecord.provider/raw_data` 投递队列）。
4. **效果验证**：
   - 安装该开源 App 与小茵记录后，无需开启 LSPosed，开源 App 会自动出现在 **设置 → 插件管理 → 已安装**（带「原生」标签且默认启用），并在设置页顶部状态卡片显示为 **「原生适配 已激活」**。

---

## 6. 调试与自动化验证

### 6.1 JVM 单元测试（不依赖真机）
使用 `plugin-testing` 提供的契约校验套件，把抓包样本放到 `src/test/resources/`：
1. **Manifest 合法性测试**：自动校验 `plugin-manifest.json` Schema、`pluginId` 规范、类型定义与 `scope.list` 一致性。
2. **URL 匹配回归测试**：验证 `isTargetUrl()` 精准放行目标接口、拒绝静态资源与埋点接口。
3. **Parser 契约测试**：验证输出记录的 `platformId` 前缀、合法 `contentFormat`、父子关系引用与 `stdMetadata` 数值合法性。

```sh
./gradlew testDebugUnitTest
```

### 6.2 真机本地侧载与队列验证
1. 构建 Debug 插件 APK：`./gradlew assembleDebug`。
2. 通过 `adb install -r` 安装，或直接将 APK 传到手机通过主 App「插件管理 → 从本地安装」导入（可同步验证权限审计与 Manifest 预览效果）。
3. 在 LSPosed 管理器中启用你的插件，勾选目标 App，重启目标 App 并浏览几篇内容。
4. 通过 ADB 检查隔离队列目录是否正常生成 `.meta` 与 `.bin`：
   ```sh
   adb shell su -c "ls -la /data/user/0/<targetPkg>/cache/index_record_queue/<pluginId>/"
   adb shell su -c "cat /data/user/0/<targetPkg>/cache/index_record_queue/<pluginId>/*.meta"
   ```
5. 打开小茵记录下拉刷新（分别测试**非 Root 广播模式**与**Root 直拉模式**），检查：
   - 首页是否正常出现记录卡片、品牌色与标签；
   - 详情页正文、图片、点赞/回复统计与评论树是否正常；
   - 「设置 → 诊断中心」漏斗数字（命中 / 入队 / 送达 / 入库）是否完整闭合。

---

## 7. 发布与提交到插件仓库

1. **固定发布签名**：妥善保管你的发布 Keystore，后续升级必须使用同一签名（主 App 仓库升级会校验 `signingCertSha256` 一致性）。
2. **Release 混淆**：开启 `isMinifyEnabled = true`，但保持 `XposedModule` 入口类与 `PluginParserService` 子类不被混淆（SDK 内置 `consumer-rules.pro` 自动保留）。
3. **发布 GitHub Release**：上传签名 APK，记录 `sha256sum` 与文件字节大小。
4. **提交仓库索引**：
   - 提交至官方社区插件仓库：在官方索引仓库按规范提交 PR（CI 自动下载 APK 校验 SHA-256、签名一致性、Manifest Schema 及零危险权限审计）。
   - 自建独立插件源：直接用模板自带的 GitHub Actions 生成并部署到你自己的 GitHub Pages `index.json`，用户复制链接填入主 App「仓库源管理」即可订阅更新。
