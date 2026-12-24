# 02. 插件协议、IPC 契约与 SDK 接口设计

本文档定义主 App（`com.melonhu.indexrecord`）与所有插件 APK 之间的稳定契约。契约设计遵循**版本化、向后兼容、进程隔离与最小权限**四项原则。

---

## 1. 插件发现与清单声明机制

### 1.1 AndroidManifest 约定

每个插件或原生适配的开源 App APK 必须包含以下声明（默认纯插件不声明 `LAUNCHER` Activity，开源宿主 App 保留自身正常桌面入口）：

1. **LSPosed 模块声明（仅 `integrationMode = "XPOSED_MODULE"` 需要，LibXposed API 102）**：
   - `META-INF/xposed/module.prop`（`minApiVersion=102`, `staticScope=true`, `exceptionMode=protective`）
   - `META-INF/xposed/java_init.list`（指向插件的 `XposedModule` 入口类）
   - `META-INF/xposed/scope.list`（声明本插件 Hook 的目标 App 包名列表）
   - `META-INF/xposed/native_init.list`（可选，仅 Native Hook 插件需要）
   > **开源 App 原生适配（`integrationMode = "NATIVE_HOST_APP"`）不需要 `META-INF/xposed/` 与 LSPosed 依赖**。
2. **主 App 插件发现声明**：
   - 暴露一个 `Service`（即使采用“Hook/宿主侧直出标准记录” `CANONICAL_DIRECT` 模式，也暴露轻量发现 Service 供主 App 发现与状态握手），绑定统一 Intent Action：
     - Action：`com.melonhu.indexrecord.action.PLUGIN_SERVICE`
   - 在 `<service>` 上附带 `<meta-data>` 指向插件的 JSON 清单资产路径与协议版本：
     ```xml
     <service
         android:name=".PluginEntryService"
         android:exported="true">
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
     ```
   - 声明对主 App 及目标 App 的包可见性：
     ```xml
     <queries>
         <package android:name="com.melonhu.indexrecord" />
         <package android:name="com.example.targetapp" />
     </queries>
     ```

> **为什么使用 `android:permission` 保护插件 Service？**
> 主 App 声明 `<permission android:name="com.melonhu.indexrecord.permission.BIND_PLUGIN" android:protectionLevel="signature" />`（或插件侧在 `onBind` 校验调用方包名 + 签名指纹）。实际上，由于第三方插件无法与主 App 共享 `signature` 权限（Android 只允许同签名方持有 `signature` 权限），正确做法是：**不在 Manifest 写 `signature` 权限，而是在插件的 `PluginParserService.onBind()` / AIDL 入口通过 `Binder.getCallingUid()` 校验调用方包名为 `com.melonhu.indexrecord`（且可选校验官方签名 SHA-256）**，防止设备上其他任意 App 绑定并滥用插件服务！

### 1.2 主 App 发现机制

主 App 在 `AndroidManifest.xml` 中声明：
```xml
<queries>
    <intent>
        <action android:name="com.melonhu.indexrecord.action.PLUGIN_SERVICE" />
    </intent>
</queries>
<!-- 开源/LSPosed 分发渠道：用于查询动态插件所声明的目标 App 版本号（诊断健康度）与应用图标 -->
<uses-permission android:name="android.permission.QUERY_ALL_PACKAGES" />
```

主 App 启动及监听 `ACTION_PACKAGE_ADDED / REPLACED / REMOVED` 时：
1. 调用 `PackageManager.queryIntentServices(Intent("com.melonhu.indexrecord.action.PLUGIN_SERVICE"), PackageManager.GET_META_DATA)`。
2. 过滤协议版本 `protocol_version` 在主 App 支持范围 `[MIN_PROTOCOL, MAX_PROTOCOL]` 内的插件。
3. 通过 `createPackageContext(pluginPkg, 0).assets.open(manifestPath)` **零启动插件进程**即可直接读取 `plugin-manifest.json`、插件图标与版本信息，避免扫描阶段拉起十几个插件后台进程！

---

## 2. `plugin-manifest.json` 完整 Schema 规范

每个插件 APK 的 `assets/plugin-manifest.json` 完整描述该插件的身份、能力、平台元数据与 UI 适配信息：

```json
{
  "schemaVersion": 1,
  "pluginId": "com.example.indexrecord.plugin.mastodon",
  "name": "Mastodon 插件",
  "nameI18n": {
    "zh": "长毛象 (Mastodon)",
    "en": "Mastodon"
  },
  "description": "自动记录 Mastodon 嘟文与回复浏览历史",
  "author": "CommunityDev",
  "homepage": "https://github.com/example/indexrecord-plugin-mastodon",
  "minHostVersionCode": 100,
  "protocolVersion": 1,
  "capabilities": {
    "integrationMode": "XPOSED_MODULE",
    "pipelineMode": "RAW_AND_PARSER",
    "rootPullSupported": true,
    "requiresNativeHook": false,
    "supportsDiagnostics": true
  },
  "platforms": [
    {
      "platformId": "mastodon",
      "displayName": "Mastodon",
      "displayNameI18n": {
        "zh": "长毛象",
        "en": "Mastodon"
      },
      "brandColor": "#6364FF",
      "badgeBgColor": "#171A21",
      "badgeTextColor": "#FFFFFF",
      "defaultPackage": "org.joinmastodon.android",
      "relatedFilterTabs": [
        { "recordType": "review", "label": "评测" },
        { "recordType": "topic", "label": "讨论" }
      ],
      "targetPackages": [
        {
          "packageName": "org.joinmastodon.android",
          "label": "Mastodon 官方客户端",
          "minVersionCode": 1
        },
        {
          "packageName": "org.joinmastodon.android.sk",
          "label": "Moshidon"
        }
      ],
      "recordTypes": [
        {
          "type": "post",
          "label": "嘟文",
          "labelI18n": { "zh": "嘟文", "en": "Post" },
          "role": "PRIMARY",
          "supportsLocalReplies": true,
          "layoutTemplate": "standard",
          "homeGroupKind": ""
        },
        {
          "type": "comment",
          "label": "回复",
          "labelI18n": { "zh": "回复", "en": "Reply" },
          "role": "SECONDARY",
          "supportsLocalReplies": true,
          "layoutTemplate": "standard"
        }
      ],
      "imageRules": [
        {
          "hostSuffix": "mastodon.social",
          "upgradeHttps": true,
          "headers": {
            "Referer": "https://mastodon.social/"
          }
        }
      ],
      "deepLinkSchemes": ["https", "http", "mastodon"]
    }
  ],
  "settings": [
    {
      "key": "record_mode",
      "type": "ENUM",
      "title": "记录模式",
      "titleI18n": { "zh": "记录模式", "en": "Record Mode" },
      "description": "阅读模式仅记录点进详情的内容；推送模式会记录时间流中刷到的全部内容",
      "defaultValue": "READ",
      "options": [
        { "value": "READ", "label": "仅记录阅读（推荐）" },
        { "value": "PUSH", "label": "记录推送流" }
      ]
    }
  ]
}
```

### 2.1 字段校验约束（防恶意/脏数据）
- `pluginId`：必须匹配 `^[a-z][a-z0-9._-]{2,63}$`，**必须与插件 APK 的 `applicationId` 一致**（防冒名顶替，确保全局唯一）。
- `platformId`：必须匹配 `^[a-z][a-z0-9_]{1,31}$`；多插件声明同一 `platformId` 时，主 App 仅允许同时启用其中一个（防止重复抓取与 ID 覆盖）。
- `targetPackages[].packageName`：必须匹配 `^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$`，禁止系统关键包黑名单（详见 [03-root-mode-compatibility.md](./03-root-mode-compatibility.md)）。
- `capabilities.integrationMode`（可选，默认 `"XPOSED_MODULE"`）：
  - `"XPOSED_MODULE"`：传统独立 LSPosed 模块插件，通过 Xposed Hook 目标 App。
  - `"NATIVE_HOST_APP"`：开源客户端 App 原生适配自身内容同步，**无需 LSPosed**。为防止越权伪装其他应用，声明 `"NATIVE_HOST_APP"` 时，`targetPackages` **只能包含自身包名（`packageName == pluginId`）**；主 App 发现后默认自动信任并启用（在「已安装」与设置页顶部卡片直接显示为「原生适配 已激活」，且不将宿主正常联网权限误报为风险）。
- `capabilities.pipelineMode`：
  - `RAW_AND_PARSER`：Hook 落盘原始报文，由插件 `IPluginParserService` 解析。
  - `CANONICAL_DIRECT`：Hook 直接落盘标准记录信封，无需调用解析服务。
  - `HYBRID`：两者混用（按条目 `contentType` 自动分发）。
- `imageRules`：仅允许静态 `Referer` / `User-Agent` / `Accept` 三个安全 Header 键，禁止注入 `Cookie` / `Authorization`。
- `badgeBgColor` / `badgeTextColor`（可选，格式 `#RRGGBB` 或 `#AARRGGBB`）：覆盖首页与搜索卡片上该平台的徽章底色与字色（例如 X 声明 `#000000` / `#FFFFFF`），不影响详情页关联卡和统计图表的主题色。
- `relatedFilterTabs`（可选）：声明 `subject_collection` 原型页底部的关联记录筛选标签顺序与中文文案（如豆瓣声明 `interest=短评`、`review=长评`、`topic=讨论`）。
- `recordTypes[].layoutTemplate`：路由详情页的唯一声明来源，取值为 `standard`、`subject_collection`、`qa_question`、`forum_thread` 四者之一；对于论坛贴吧类平台，主帖、楼层、楼中楼三种类型均需声明 `forum_thread`。
- `recordTypes[].homeGroupKind`（可选）：控制首页连续相同目标记录的折叠分组行为，支持 `"ANSWERS"`（问答折叠卡）与 `"COLLECTION_ITEMS"`（条目短评折叠卡）。

---

## 3. 队列存储协议 v2（目标 App 私有目录）

### 3.1 目录隔离规范

为支持多个插件安全并存（包括多个插件 Hook 同一个目标 App 的场景），目标 App 私有缓存目录升级为按 `pluginId` 分目录隔离：

```text
/data/user/<userId>/<targetPackage>/cache/index_record_queue/
└── <pluginId>/
    ├── .sync.lock                    # 该插件独立的 POSIX 文件锁（永不删除）
    ├── .hook_active                  # 最近激活时间戳与框架名心跳标记（供 Root 模式探测）
    ├── 1766400000123_<uuid>.bin      # 原始响应字节、标准信封字节或诊断帧（index-record-diag://funnel）
    ├── 1766400000123_<uuid>.meta.tmp # 未提交元数据（不参与同步）
    └── 1766400000123_<uuid>.meta     # 原子 rename 后的提交标记
```

> **向后兼容**：过渡期内主 App 仍可兼容扫描根路径 `cache/index_record_queue/*.meta`（归属默认内置模块）。

### 3.2 `.meta` 文件格式（v2，5 行纯文本 UTF-8）

```text
<url>          # 第1行：请求 URL（换行符替换为空格）
<hostApp>      # 第2行：宿主目标包名（如 org.joinmastodon.android）
<contentType>  # 第3行：MIME 类型（如 application/json、application/x-protobuf、application/vnd.indexrecord.canonical+json;version=1）
<timestamp>    # 第4行：捕获时间戳（毫秒）
<pluginId>     # 第5行：归属插件 ID（如 com.example.indexrecord.plugin.mastodon）
```

### 3.3 原子提交与消费保证（沿用现网可靠机制）
1. 写 `.bin` → `fsync` → close；
2. 写 `.meta.tmp` → `fsync` → close；
3. `rename(.meta.tmp → .meta)` 作为唯一提交标记；
4. 消费确认成功后，**先删 `.meta` 再删 `.bin`**，确保故障时至多产生孤立 `.bin` 而不重复投递；
5. 损坏 `.meta` 保留并跳过，不阻塞队列后续有效条目。

### 3.4 二进制载荷编码协议（消除 `RawPayloadCodec` 硬编码）

现网 `RawPayloadCodec` 硬编码了“贴吧转 Base64，其余转 UTF-8”。在插件协议 v2 中升级为基于 `contentType` 与字节检测的通用规则：
- 当 `contentType` 声明为二进制类型（如 `application/octet-stream`、`application/x-protobuf`、`application/grpc`、包含 `;encoding=binary`）或包含非法 UTF-8 字节序列时，主 App 落库 `RawData` 时自动标记 `payloadEncoding = "base64"`（或直接存储独立 Blob 文件，在 `RawData` 中存文件路径引用，同时彻底规避大报文撑爆 ObjectBox String 内存问题）。
- 当调用插件 `IPluginParserService` 时，主 App 始终以**原始无损字节（`ParcelFileDescriptor` 或 `ByteArray`）**还原交付给插件，插件无需关心主 App 内部是如何存储的。

---

## 4. 同步传输协议（非 Root 模式）

非 Root 模式下，沿用并小幅扩展现有 `HomeSyncCoordinator` → `HookCaptureClient` 链路：

1. **广播唤醒（`ACTION_SYNC`）**：
   - 主 App 汇总所有已启用插件的 `targetPackages`（去重），向每个目标包发送 `com.melonhu.indexrecord.ACTION_SYNC` 广播，携带 `sync_binder`（`IRecordSyncBridge`）。
   - 每个被激活在目标进程中的插件 SDK（`HookCaptureClient`）各自监听该广播，并用自己的独立目录 `<pluginId>` 与 `.sync.lock` 执行同步，互不干扰。
2. **Binder 直传扩展（`IRecordSyncBridge`）**：
   - 保留现有 `TRANSACTION_SYNC_FILE` (code 1) 与 `TRANSACTION_SYNC_STRING` (code 2) 兼容旧版本。
   - 新增 `TRANSACTION_SYNC_FILE_V2` (code 3)：
     ```text
     in  String url
     in  String hostApp
     in  String contentType
     in  String pluginId
     in  long   timestamp
     in  ParcelFileDescriptor payloadPfd
     out int    success (1 / 0)
     ```
   - 诊断帧继续沿用 `DiagnosticProtocol.URL_PREFIX`（`index-record-diag://funnel`），在 JSON 帧体内新增 `"plugin_id"` 字段，区分多插件统计。
3. **ContentProvider 回退（`HookDataProvider`）**：
   - `ContentValues` 新增可选字段 `pluginId`、`contentType`。
   - **动态鉴权**：`HookDataProvider.enforceCallerAllowed()` 与 `RecordSyncBridge` 从 `DynamicPlatformRegistry` 读取允许列表：
     - `allowed = enabledPlugins.flatMap { it.targetPackages } + enabledPlugins.map { it.pluginId } + mainAppPackage`
   - 当校验发现 `pluginId` 未在主 App 中启用，或调用方 UID 所属包名不在该 `pluginId` 声明的 `targetPackages` 列表中时，拒绝写入并记录安全审计日志。

---

## 5. 插件解析服务协议（`IPluginParserService` AIDL）

当主 App `DataProcessor` 处理一条非标准信封的 `RawData` 时，根据 `raw.pluginId` 找到对应已启用插件，通过 AIDL 绑定其 `PluginEntryService`：

### 5.1 AIDL 接口定义

```aidl
// package com.melonhu.indexrecord.plugin.ipc;

interface IPluginParserService {
    /**
     * 查询插件运行时信息：
     * - XPOSED_MODULE：返回 lsposed_active、lsposed_framework、lsposed_version、active_scopes
     * - NATIVE_HOST_APP：默认视为已原生激活；若宿主提供应用内同步总开关，可通过
     *   native_active (boolean，默认 true) 与 lsposed_framework (展示名称，默认"原生适配") 显式汇报
     */
    Bundle getRuntimeStatus();

    /**
     * 批量解析原始报文（按 chunk 传入，减少 IPC 往返次数）
     * @param request 包含条目元数据列表、payload 文件描述符/字节、插件当前设置快照
     * @return Bundle 包含序列化的 ParseBatchResponse（小体积直接返回，超 64KB 走只读 PFD）
     */
    Bundle parseBatch(in Bundle request);

    /**
     * 可选：向插件请求一次前置扫描/批次准备（如广告上下文预收集，默认空实现）
     */
    Bundle prepareBatch(in Bundle request);
}
```

### 5.2 大报文传输与 Binder 1MB 限制规避
Android Binder 事务缓冲区上限为 1MB（进程共享），而单条 Reddit/知乎/微博响应可能高达数 MB：
- **请求侧（主 App → 插件）**：主 App 维护全批次内联总预算（64KB）；单条超限或超出批次预算的 payload 均写入临时文件并通过只读 `ParcelFileDescriptor` 传入 `Bundle`，避免 `TransactionTooLargeException`。
- **响应侧（插件 → 主 App）**：解析结果 JSON 超过 64KB（`MAX_INLINE_RESPONSE_BYTES`）时，插件写入临时文件的只读 `ParcelFileDescriptor` 返回，主 App 限额读取完毕后关闭，插件侧滚动回收旧 PFD。
- **执行路径与隔离边界**：官方同签名插件优先通过隔离 `PathClassLoader` 快速路径调用 `invokeParseBatchInProcess`（避免 MIUI/HyperOS/ColorOS 自启动拦截 `bindService`）；所有第三方/社区插件严格通过独立进程 AIDL 执行，确保零权限沙箱不被击穿。

### 5.3 批处理、生命周期与熔断保护
- **按插件分组批调**：`DataProcessor` 读取一个 Chunk（25 条 `RawData`）后，按 `pluginId` 分组调用 `parseBatch`，大幅降低跨进程 IPC 开销。
- **空闲自动解绑**：解析批次完成后保持绑定 15 秒（应对连续同步），超时后自动 `unbindService()`，释放插件进程内存。
- **超时与熔断**：
  - 单次 `parseBatch` 超时阈值：**15 秒**。
  - 若插件进程连续触发 3 次 `DeadObjectException` / 超时 / 非法响应，主 App 将该批次 `RawData` 标记保留（不删除），自动**熔断暂停**该插件解析（不影响其他插件），在插件管理页与诊断中心高亮告警，用户可手动“重置并重试”。

---

## 6. 标准记录与扩展元数据契约（`PluginRecord`）

无论是轨道 1（AIDL 解析输出）还是轨道 2（Hook 侧标准信封直出），最终都产出统一的 JSON 结构 `PluginParseBatchResponse`：

```json
{
  "protocolVersion": 1,
  "results": [
    {
      "rawId": 1024,
      "status": "SUCCESS",
      "reason": null,
      "diagnostics": [
        { "stage": "extract_comments", "message": "1 item skipped: missing id" }
      ],
      "records": [
        {
          "platform": "mastodon",
          "recordType": "post",
          "sourceApp": "org.joinmastodon.android",
          "platformId": "mastodon_post_113456789",
          "canonicalId": "mastodon_post_113456789",
          "title": "",
          "content": "这是一条 **Markdown** 正文",
          "contentFormat": "markdown",
          "authorId": "acct_42",
          "authorName": "Alice",
          "authorAvatar": "https://files.mastodon.social/avatars/42.png",
          "sourceUrl": "https://mastodon.social/@alice/113456789",
          "parentId": "",
          "rootId": "",
          "relationKind": "NONE",
          "publishTime": 1766399000000,
          "captureTime": 1766400000123,
          "readVisitKey": null,
          "upsertOnly": false,
          "mergePolicy": "PREFER_LONGER_BODY",
          "bodyComplete": true,
          "visitMode": "IMMEDIATE",
          "stdMetadata": {
            "likeCount": 128,
            "commentLikeCount": null,
            "dislikeCount": null,
            "replyCount": 14,
            "commentReplyCount": null,
            "repostCount": 23,
            "quoteCount": null,
            "shareCount": null,
            "bookmarkCount": 5,
            "favoriteCount": null,
            "viewCount": null,
            "danmakuCount": null,
            "coinCount": null,
            "batteryCount": null,
            "score": null,
            "useScoreMetric": false,
            "commentsHasNextPage": null,
            "ipLocation": null,
            "coverUrl": null,
            "images": ["https://files.mastodon.social/media/1.jpg"],
            "durationSec": null,
            "likeLabel": "收藏",
            "replyLabel": "回复",
            "authorHeadline": null,
            "starRating": null,
            "contextLabel": null,
            "previewText": null,
            "previewFormat": null,
            "forumName": null,
            "forumSuffix": null,
            "floorNumber": null,
            "subFloorNumber": null,
            "threadTitle": null,
            "replyToName": null,
            "replyToId": null,
            "groupTitle": null,
            "groupTypeLabel": null,
            "extraBadges": ["公开"],
            "subject": null,
            "qa": null,
            "refTarget": null
          },
          "extraMetadataJson": "{\"instance\":\"mastodon.social\"}"
        }
      ],
      "patches": [
        {
          "platform": "mastodon",
          "platformId": "mastodon_post_113456780",
          "matchParentId": "",
          "matchRecordType": "",
          "matchExtraKey": "",
          "matchExtraValue": "",
          "fillMissingTitle": "补全的父帖标题",
          "setTitle": null,
          "fillMissingParentId": null,
          "setParentId": null,
          "mergeExtraJson": null
        }
      ],
      "readVisits": [
        {
          "platform": "mastodon",
          "postId": "mastodon_post_113456789",
          "token": "visit-token-1",
          "captureTime": 1766400000123
        }
      ]
    }
  ]
}
```

### 6.1 契约硬性约束与声明式字段语义（主 App 入库边界强校验）
1. `status` 必须为 `SUCCESS` | `PARTIAL` | `IGNORED` | `FAILURE`（完全对齐现有 `ParseResult` 语义：`SUCCESS`/`IGNORED` 消费 `RawData`；`FAILURE` 保留；`PARTIAL` 落库有效记录并保留 `RawData` 及诊断）。
2. `platform` 必须属于该插件 Manifest 已声明的 `platforms` 之一（**防止插件跨平台污染其他插件数据**）。
3. `recordType` 必须属于该平台在 Manifest 中已声明的 `recordTypes` 之一。
4. `platformId` 必须非空且以 `<platform>_` 开头（防唯一索引跨平台碰撞）。
5. `contentFormat` 必须为 `plain_text` | `html` | `markdown` | `markdown_math` 四者之一；未知或为空按现网原则判定为无效记录并报错，绝不盲目回退。
6. `canonicalId` / `rootId` / `relationKind` 直接落库到 `UniversalRecord` 的可空索引列（同时镜像写入 `_std`），支撑主 App `RecordGraphRepository` 执行平台无关的通用图谱查询；历史老数据则由隔离的 `legacy/LegacyRecordCompat.kt` 只读回退兼容。
7. `mergePolicy` 与 `bodyComplete` 声明主 App 在重复捕获同 `platformId` 时的合并策略：
   - `DEFAULT`：默认空白补齐；
   - `PREFER_LONGER_BODY`：优先保留更长正文并合并非空扩展字段；
   - `PRESERVE_FULL_BODY`：优先保留 `bodyComplete = true` 的完整正文，避免后续列表预览截断覆盖；
   - `MERGE_EXTRA_NON_EMPTY`：对 `_std` 执行非空深合并（其中 `_std.subject` 按字段非空合并，`_std.qa.topics`/`answerRefs` 按 `id` 并集合并）；
   - `NO_SNAPSHOT_AUXILIARY`：仅更新索引，不向 `RecordSnapshot` 写入浏览历史快照（适用于辅助列表帧）。
8. `visitMode = "DEFERRED_CORRELATE"` 配合 `readVisits` 触发主 App 通用 `DeferredVisitCorrelator`（`[-30s, +120s]` 窗口内将完整正文捕获与真实阅读信号配对生成单条历史快照）。
9. 增强型 `patches` 支持三种目标匹配模式：按 `platformId` 精准更新、按 `matchParentId + matchRecordType` 扇出更新子记录（如条目改名同步短评标题、推文与评论重绑）、按 `matchRecordType + matchExtraKey/Value` 回填未绑定 `parentId` 的记录（如问答问题到达后回绑已缓存回答）。
10. `stdMetadata` 映射存入 `UniversalRecord.extraMetadata` 的 `"_std"` 子对象中，结构化原型槽位（`_std.subject`、`_std.qa`、`_std.ref_target`、`_std.forum_*`、`_std.group_*`）由四大通用详情页和首页分组卡直接消费。

---

## 7. 安全模型与信任分级

插件具备 LSPosed Hook 能力，因此安全设计必须前置：

| 安全维度 | 设计策略 |
|---|---|
| **签名信任分级** | ① **官方插件**（签名指纹匹配内置官方公钥）：默认信任；<br/>② **官方/认证仓库插件**（APK SHA-256 与签名指纹与仓库索引一致）：首次启用需确认目标包；<br/>③ **本地侧载/未认证插件**：明确标注「本地/未验证」，展示签名 SHA-256 指纹，用户二次确认后才允许启用。 |
| **敏感权限静态审计** | 主 App 通过 `PackageManager.GET_PERMISSIONS` 扫描插件声明的权限：<br/>- 正常插件**不需要任何危险权限，甚至不需要 `INTERNET` 权限**；<br/>- 若某插件声明了 `INTERNET`、读写存储、通讯录、定位等权限，在插件卡片和启用弹窗中以**醒目警告徽章**标出（“该插件声明了联网权限，存在数据外传风险”），由用户自行决定是否信任。 |
| **防跨平台数据投毒** | 校验 `pluginId` → `platformId` 归属与 `Binder.getCallingUid()` → `targetPackages` 归属；A 插件永远无法写入或覆盖 B 插件的数据。 |
| **防外部调用插件服务** | SDK 的 `PluginParserService` 默认校验调用方 UID 属于 `com.melonhu.indexrecord`（可配置允许 Debug 签名方便本地开发），拒绝第三方恶意 App 蹭调插件服务。 |
| **防解析器 DoS / OOM** | 单条响应上限（默认 16MB）、单批记录上限（默认 500 条）、独立进程隔离 + 15s 超时 + 3 次连续崩溃自动熔断。 |

---

## 8. `indexrecord-plugin-sdk` 模块规划

为避免插件开发者重复拷贝 `HookContext`、`OkHttpHookHelper`、`CaptureQueue` 等基础设施代码，主仓库（或独立 SDK 仓库）发布轻量 Maven 产物（可通过 JitPack / Maven Central 分发）：

```text
sdk/
├── plugin-api          # 纯 Java/Kotlin 契约：PluginProtocol 常量、PluginRecordDto、StandardMetadataDto、PluginItemResultDto、AIDL 接口
├── plugin-hook-core    # 运行在目标 App 进程（纯 Java，零 Kotlin 运行时依赖以极小化侵入！）：
│                       #   BasePluginModule、HookContext、OkHttpHookHelper、ReflectionHelper、
│                       #   HookCaptureClient v2、CaptureQueue v2、HookCounters
├── plugin-parser-core  # 运行在插件自身进程：
│                       #   PluginParserService 基类（自动处理 UID 鉴权、PFD 大报文读写、JSON 编解码）、
│                       #   LegacyRawParserService、PluginMetadataHelpers
└── plugin-testing      # JVM 单元测试工具：ManifestContractVerifier
```

> **关键工程细节**：`plugin-hook-core` 刻意保持**纯 Java 且零第三方依赖**（延续现网 `hook/*.java` 的优秀实践），这样每个插件 APK 注入到目标 App 进程时不会引入 Kotlin stdlib / Gson / OkHttp 冲突，体积可控制在 100~300 KB，内存占用极低。
