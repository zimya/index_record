# 01. 总体架构设计与主界面无侵入改造方案

## 1. 架构选型决策（ADR）：为什么选择「独立 LSPosed 模块 APK」

在 Android + LSPosed 环境下，实现多插件 Hook 架构主要有两种技术路线：

- **方案 A（推荐）：独立 LSPosed 模块 APK 架构（Multi-APK LSPosed Plugins）**
  - 每个插件本身是一个标准的、轻量级的 Android APK，内置 `META-INF/xposed/` 声明（LibXposed API 102），独立被 LSPosed 加载到其目标 App 进程中，并通过标准跨进程协议与主 App 协作。
- **方案 B（否决）：单 Xposed 宿主 + 动态加载插件 DEX/JAR**
  - 主 App 继续作为唯一 LSPosed 模块，用户在主 App 内下载第三方 `.dex`/`.jar` 插件包，由主 App 在目标 App 进程启动时动态通过 `DexClassLoader` / `InMemoryDexClassLoader` 加载执行。

### 1.1 关键维度对比

| 评估维度 | 方案 A：独立 LSPosed 模块 APK（推荐） | 方案 B：单宿主动态加载 DEX/JAR |
|---|---|---|
| **LSPosed `staticScope` 兼容性** | **原生兼容**。每个插件在 `scope.list` 精确声明自己需要的目标包，用户只需为已装插件勾选作用域。 | **冲突**。主 App 若保持 `staticScope=true`，新增社区平台仍需重编主 App；关闭静态作用域后 LSPosed 无法推荐作用域，用户体验差。 |
| **Android 14+ / SELinux 限制** | **零冲突**。由 Zygote/LSPosed 原生加载 APK 代码，天然绕开宿主进程跨目录读取的 SELinux 限制与只读 DEX 强制校验。 | **极高风险**。目标 App（`untrusted_app`）受 SELinux 隔离无法直接读取主 App 私有目录中的 `.dex`；走 Binder 传输字节码到内存加载则面临大包开销、类加载器泄漏与部分 ROM 拦截。 |
| **原生层 Hook（`.so` / NDK）支持** | **原生支持**。如 PiliPlus 需要 `libindexrecord_pili.so` 挂钩 Flutter BoringSSL，独立 APK 可自带 `jniLibs` 与 `native_init.list`。 | **极难支持**。跨进程动态释放并 `System.load` 第三方 `.so` 在 Android 10+ W^X 策略下几乎不可行。 |
| **安全隔离与签名信任** | **OS 级隔离**。Android 强制校验 APK 签名，每个插件运行在独立的 UID 与进程中，崩溃或异常不连累主 App 与其他插件。 | **高风险**。第三方代码直接运行在主 App 的 Xposed 模块上下文，难以隔离且极易引发整机作用域失效。 |
| **维护与发版效率** | **极高**。单个平台改版只需更新 ~200KB 的插件 APK；主 App 稳定发版，不受平台频繁改版牵连。 | 同样独立更新，但受限于上述安全与底层加载问题，维护复杂度成倍增加。 |
| **用户配置成本（权衡点）** | **略高**。安装新插件后需在 LSPosed 管理器中启用该插件并勾选作用域（可在插件管理页提供一键引导缓解）。 | 较低（仅启用一个主模块，但仍需手动在列表中找包名勾选）。 |

**决策结论**：采用 **方案 A（独立 APK 架构）**，并同时支持两种接入形态：
- **标准 LSPosed 插件模块（`XPOSED_MODULE`，默认）**：独立轻量模块 APK，声明 `META-INF/xposed/` 注入第三方闭源/未适配宿主 App。
- **开源 App 原生适配（`NATIVE_HOST_APP`）**：已合并「支持 Index Record」PR 的开源客户端 App 无需 LSPosed 与 `META-INF/xposed/`，直接在自身 APK 中声明 `PLUGIN_SERVICE` 与 `integrationMode = "NATIVE_HOST_APP"`，即可由主 App 直接发现、激活并接收标准记录。

主 App 与插件/原生适配应用通过标准化的**文件队列 + IPC（Binder / ContentProvider / AIDL）**解耦，彻底规避动态加载在 Android 14–16 上的兼容性与安全黑洞。

> **桌面图标整洁性**：纯插件 APK 默认**不声明 `LAUNCHER` Activity**，不会污染用户手机桌面；开源 App 原生适配则保持自身正常桌面入口。插件的浏览、配置、状态查看与卸载全部收口在主 App 的「插件管理」界面中。

---

## 2. 核心职责划分：解析器（Parser）归属与双轨管线

一个核心架构问题是：**平台专属的数据解析（Raw Payload → `UniversalRecord`）应该放在主 App 还是插件中？**

如果解析器留在主 App，那么插件只能针对“主 App 已知的平台和既有接口格式”做 Hook，社区将无法通过插件接入新平台，也无法在不更新主 App 的情况下修复平台 JSON 字段改名。反之，如果把重解析逻辑直接塞进目标 App 的 Hook 进程里，又会导致目标 App 进程内存膨胀、引入 Jsoup/Gson/Protobuf 依赖冲突或阻塞宿主网络线程。

因此，本设计采用 **「采集与解析分离，两者同属插件 APK，运行在不同进程」** 的架构，并提供**双轨采集管线**：

```mermaid
flowchart LR
    subgraph HostProc["目标 App 进程（仅轻量 Hook）"]
        A1["轨道 1：原始报文采集<br/>(OkHttp / Native TLS / Protobuf)"]
        A2["轨道 2：标准记录直出<br/>(内存对象 Hook，如 B站/强加密客户端)"]
    end

    subgraph Queue["统一本地队列 + 双通道拉取"]
        Q["cache/index_record_queue/&lt;pluginId&gt;/<br/>(.meta + .bin)"]
    end

    subgraph MainApp["主 App 进程"]
        Raw["RawData 暂存表"]
        Router{"Content-Type 判断"}
        Core["核心处理引擎<br/>去重合并 / 快照历史 / Diff / 索引 / 统计"]
        DB["UniversalRecord &<br/>RecordSnapshot"]
    end

    subgraph PluginProc["插件解析层"]
        Parser["IPluginParserService<br/>(官方同签走隔离 PathClassLoader 快速路径，<br/>第三方/社区插件强制独立进程 AIDL)"]
    end

    A1 --> Q
    A2 --> Q
    Q -->|Broadcast+Binder / Root 直拉| Raw
    Raw --> Router
    Router -->|原始格式 JSON/HTML/Proto| Parser
    Parser -->|返回 PluginRecord 列表| Core
    Router -->|application/vnd.indexrecord.canonical+json| Core
    Core --> DB
```

### 2.1 轨道 1：原始采集 + 插件独立进程解析（主流推荐）
- **适用场景**：90% 以上平台（知乎、豆瓣、X、微博、Threads、Reddit、贴吧、酷安、虎扑、小黑盒、Bluesky、NGA、PiliPlus 等）。
- **工作流程**：
  1. 插件的 LSPosed Hook 运行在目标 App 进程，只做 URL 白名单过滤与原始字节落盘，零重依赖、零解析耗时。
  2. 主 App 通过标准广播同步或 Root 模式把原始字节拉回主 App 的 `RawData` 表（保留了现有“解析失败可重试、不丢原始报文”的黄金特性！）。
  3. 主 App `DataProcessor` 按批次绑定对应插件 APK 的 `IPluginParserService`（运行在插件自己的轻量独立进程中），传入原始报文与当前插件配置，获取标准化的 `PluginRecord` 列表。
  4. 主 App 将解析结果交由核心引擎完成入库、关系补全、不可变历史快照（`RecordSnapshot`）与搜索索引更新。

### 2.2 轨道 2：Hook 侧标准记录直出（Canonical Direct Emit）
- **适用场景**：无法获取干净原始 HTTP 报文、只能在目标 App 内存业务层 Hook 已反序列化对象的场景（如现网 `BilibiliComments.java` / `BilibiliOpus.java`，或使用私有加密协议且在业务层已解密为 Java 对象的客户端）。
- **工作流程**：
  1. 插件 Hook 直接在目标 App 进程将内存对象序列化为符合标准记录信封格式的 JSON，写入队列时标记 `contentType = application/vnd.indexrecord.canonical+json;version=1`。
  2. 主 App 拉取到该条目后，识别到标准信封格式，**直接反序列化进入核心处理引擎**，无需再次唤起插件解析进程。

### 2.3 职责边界总表

| 能力域 | 主 App (`index_record`) | 插件 APK (`plugin-*`) |
|---|---|---|
| LSPosed Hook / Native Hook | 不负责 | **完全负责** |
| 原始报文缓存队列写入 | 不负责 | **通过 SDK 写入标准目录** |
| 跨进程同步拉取（广播/Binder/Provider/Root） | **完全负责** | 仅响应 SDK 同步广播（Root 模式无需响应） |
| 原始报文持久化与失败重试（`RawData`） | **完全负责** | 不接触主 App 数据库 |
| 原始报文解析（Raw → `PluginRecord`） | 仅调度与验收 | **完全负责**（轨道 1 在插件进程 / 轨道 2 在 Hook 侧） |
| 平台配置项渲染与持久化 | **负责 UI 渲染与存储，解析时下发** | 仅在 Manifest 声明 Schema 并在解析时消费 |
| 去重合并（`RecordIdentity`） | **完全负责** | 通过标准字段提供 `canonicalId` / `platformId` |
| 关系图谱与评论树聚合 | **完全负责** | 提供 `relationKind`、`parentId`、`rootId` |
| 不可变阅读历史与 Diff（`RecordSnapshot`） | **完全负责** | 可选提供访问去重键（`visitKey`，用于类似 Reddit READ 模式） |
| 正文渲染（Plain / HTML / Markdown / Math） | **完全负责** | 必须输出合法的 `contentFormat` 与正文文本 |
| 混合搜索（FTS5 + 向量 Embedding + 图片 OCR） | **完全负责** | 不涉及 |
| 图片防盗链加载 | **统一拦截器执行** | 在 Manifest 声明静态域名/Header/HTTPS 升级规则 |
| 数据备份、导出、统计报表、诊断汇总 | **完全负责** | 按标准上报采集漏斗计数与解析诊断阶段 |
| 主界面可视化（首页、搜索、统计、详情） | **完全负责，基本不变** | 不提供主界面 UI（仅提供元数据与可选独立设置页） |

---

## 3. 主 App 核心子系统的插件化改造清单

现有代码库中，平台信息在多个模块以硬编码 `when (platform)` / `PlatformCatalog` 形式存在。为了实现**“装上新插件后，主 App 无需改一行代码即可完整汇总、处理和展示”**，主 App 需将以下 8 个耦合点重构为“内置兜底 + 插件注册表动态融合”：

### 3.1 `PlatformCatalog` → `DynamicPlatformRegistry`
- **现状**：`PlatformCatalog.kt` 静态维护 14 个平台、20 个包名与 25 种内容类型文案。
- **改造**：
  - 引入 `DynamicPlatformRegistry`，启动及插件安装/卸载/启停时实时刷新内存快照（`StateFlow`）。
  - 合并来源：① 内置遗留平台（过渡期，优先级低于同 `platformId` 的已启用外部插件）；② 所有已启用插件的 `plugin-manifest.json`；③ 数据库中已有历史记录但插件已卸载的兜底缓存（持久化一份 `PluginDescriptorCache` 到本地，保证**卸载插件后历史存档的平台名称、类型名、品牌色依然正常显示，不会退化成裸 ID！**）。

### 3.2 内容策略与统计口径（`RecordContentPolicy` & `ContentStructure`）
- **现状**：`RecordContentPolicy.primaryTypesByPlatform` 和 `ContentStructure.supportsLocalReplies` 硬编码各平台主/次内容类型。
- **改造**：
  - 插件在 Manifest 的 `recordTypes` 中显式声明每个类型的属性：
    - `role`: `PRIMARY`（首页默认显示，默认计入统计）或 `SECONDARY`（回复/评论/楼层，受“统计回复和评论”开关及搜索筛选控制）。
    - `supportsLocalReplies`: 是否支持在详情页展示本地回复区。
    - `layoutTemplate`: `standard` | `qa_question` | `subject_collection` | `forum_thread`（直接复用主 App 现有的 4 套成熟详情布局）。
  - 保持既有安全原则：**未声明的类型不自动获得主内容资格**；插件必须显式声明。

### 3.3 身份与关系契约（`RecordIdentity` & `RecordRelations`）
- **现状**：`RecordIdentity.kt` 硬编码 Twitter/Coolapk 多角色合并规则；`RecordRelations.kt` 通过 `parentId` 前缀猜测关系类型；`RecordCommentSelection.kt` 硬编码 Bilibili/Netease/Reddit 断链归属逻辑。
- **改造**：
  - 所有插件输出的 `platformId` 必须带有 `<platformId>_` 前缀（或由主 App 在入库边界校验命名空间隔离，防止不同插件之间的 `platformId` 唯一键冲突）。
  - 引入标准关系与身份字段（存储在 `UniversalRecord.extraMetadata` 的保留命名空间 `"_std"` 中，零破坏现有 ObjectBox 表结构！）：
    - `_std.canonical_id`：跨角色统一身份（若省略则等于 `platformId`）。
    - `_std.relation_kind`：`reply_to` | `answer_to_question` | `belongs_to_subject` | `floor_in_thread` | `references_content`。
    - `_std.root_id`：评论/楼层所属的顶层内容 ID（`RecordCommentSelection` 可通用地按 `root_id` 兜底归属断链回复，无需再为每个新平台写专用查询函数！）。

### 3.4 通用展示元数据与统计指标（`PlatformMetadataAdapters` & `EngagementMetadata`）
- **现状**：每个平台在 `EngagementMetadata.kt` 中有专属的 key 映射，未知平台返回空 `EngagementMetadata()`。
- **改造**：
  - 在 `PlatformMetadataAdapters` 中新增 `StandardPluginMetadata` 适配器：当 `platform` 不是内置遗留平台（或记录包含 `_std` 块）时，统一读取标准键：
    - 互动数：`like_count`、`dislike_count`、`reply_count`、`repost_count`、`quote_count`、`share_count`、`bookmark_count`、`favorite_count`、`view_count`、`score`（支持负分）。
    - 附加信息：`ip_location`、`cover_url`、`images`、`duration_sec`、`like_label`（可选覆盖默认“点赞”文案，如“赞同”“有用”）、`reply_label`、`extra_badges`（最多 4 个轻量文本标签，如楼层号/分区名）、`comments_has_next_page`。
  - 主 App 列表卡片、详情页指标栏、评论树与无障碍读屏全部自动生效。

### 3.5 平台主题色与视觉标识（`ui/theme/Color.kt` & `StatsAppPresentation.kt`）
- **现状**：`getPlatformBrandColor` / `getPlatformThemeColor` 硬编码各平台颜色，未知平台回退为 `IndexBlue` / `IndexDarkBlue`。
- **改造**：
  - 插件 Manifest 允许声明品牌主色 `brandColor`（HEX，如 `#0084FF`），主 App 基于 Material 3 HCT/Tonal 算法自动派生浅色/深色模式的 `container` 与 `text` 配色，保证视觉风格与原界面完全统一且符合对比度规范；未声明时沿用现有哈希色/默认主题色。

### 3.6 原文链接跳转（`RecordSourceLink.kt`）
- **现状**：为各内置平台硬编码 URL 拼装逻辑。
- **改造**：
  - 优先使用记录自身的 `sourceUrl`（只要是合法 `http/https` 或插件 Manifest 中白名单声明的 App DeepLink Scheme），由 `RecordSourceLink` 通用分支直接打开，或按插件声明的 `urlTemplates` 格式化。

### 3.7 图片防盗链拦截器（`PlatformImageInterceptor.kt`）
- **现状**：硬编码豆瓣、酷安、知乎、微博、Bilibili、网易云规则。
- **改造**：
  - 允许插件在 Manifest 声明纯声明式的 `imageRules`（主机后缀匹配 + 静态 `Referer` / `User-Agent` + `upgradeHttps: Boolean`）。
  - `PlatformImageInterceptor` 动态读取 `DynamicPlatformRegistry` 的规则表，Coil UI 渲染与 `ImageSearchProcessor` OCR 检索自动共用。

### 3.8 数据处理与状态化阅读策略（`DataProcessor` & `CaptureProcessing`）
- **现状**：`objectBoxCaptureProcessing` 硬编码了 X/微博/Threads/Bluesky 的模式过滤、Reddit 的 READ 暂存缓冲与 Douban 的标题补全。
- **改造**：
  - 常规模式过滤（`PUSH` / `READ`）：主 App 将插件当前配置（如 `record_mode=READ`）随请求传入 `IPluginParserService`，由插件 Parser 直接返回 `Ignored("Disabled by recording mode")`。
  - 关联补全（类似豆瓣标题补全 / Twitter 关系补全）：`ParseResponse` 支持附带轻量 `RecordPatch` 列表（按 `(platform, platformId)` 对已存记录执行仅补空字段的增量回写），复用主 App 事务与快照冻结语义。
  - 访问级阅读去重（类似 Reddit READ 暂存）：支持插件在 `PluginRecord` 上提供可选的 `readVisitKey`（相同访问键不重复生成阅读历史快照，但可更新当前索引）和 `upsertOnly = true`（仅更新索引不记作阅读事件），覆盖绝大多数客户端的预加载去重需求。

---

## 4. 「原界面基本不变」原则与增量入口设计

为严格遵守用户「原界面基本不变」的要求：

1. **底部导航栏保持 4 个 Tab 不变**：依然是 `首页` / `搜索` / `统计` / `设置`，不新增第 5 个底部 Tab。
2. **首页、搜索、统计、详情、历史页面交互与视觉结构保持不变**：
   - 首页筛选弹窗、搜索筛选器、统计分布图自动从 `DynamicPlatformRegistry` 获取已安装/有数据的平台与类型列表。
   - 已有历史数据无论插件是否仍处于安装状态，均可正常浏览、检索、统计、对比 Diff 与导出。
3. **新增能力收口在「设置」中**：
   - 在 `SettingsScreen` 中新增一个一级设置入口：**「插件管理」**（位于设置列表最顶部或 `LsposedStatusCard` 下方，含副标题显示“已启用 N 个插件 / M 个可用更新”）。
   - 改造 `LsposedStatusCard`：主 App 自身不再作为全平台模块时，该卡片平滑演进为**「采集引擎与插件总览卡片」**——上半部分汇总展示已安装插件的 LSPosed 激活状态（如“已激活 5 / 6 个插件”，展开后按插件分组展示各目标 App 激活状态），下半部分继续保留熟悉的 **Root 模式开关**。
   - `RecordSettingsScreen`（记录设置）：由硬编码 5 个下拉框升级为动态渲染各已启用插件声明的记录模式配置项；当没有插件声明记录模式时提示“暂无可配置的插件记录模式”。
   - `DiagnosticsSettingsScreen`（诊断中心）：按插件/平台展示采集漏斗与健康度，新增展示插件版本、协议版本与解析进程状态（如超时/熔断告警）。

---

## 5. 现有 15 个内置平台的渐进迁移策略

为了避免“大爆炸式重写”导致老用户升级后所有平台突然不可用，建议采用 **三步平滑迁移**：

1. **兼容并存期（v1.x）**：
   - 主 App 仍保留现有 15 个内置 Hook 与 Parser 作为「内置合集插件（Built-in Bundle）」。
   - **冲突退让规则**：如果用户安装了某个平台的独立插件 APK 且在主 App 中启用了它（例如独立的 `com.melonhu.indexrecord.plugin.zhihu`），主 App 的 `DynamicPlatformRegistry` 将该 `platformId` 的优先级设为外部插件高于内置模块，并引导用户在 LSPosed 中取消主 App 对该目标包的作用域勾选（同时主 App 侧 `HookDataProvider` / `RootQueueSyncer` 自动按 `<pluginId>` 路由，不重复消费）。
2. **官方拆分发布期（v1.y）**：
   - 官方逐步将 15 个平台拆分为独立插件 APK（可按平台单拆，或提供「官方精选合集包」+「单平台插件」两种分发形态，减少普通用户在 LSPosed 逐个勾选 15 次的负担）。
   - **数据库零迁移**：外部插件沿用完全一致的 `platform`（如 `"zhihu"`）与 `platformId` 前缀（如 `"zhihu_answer_123"`），老用户的 ObjectBox 数据库中所有既有记录、阅读快照、评论树、搜索索引无缝衔接！
3. **主 App 纯净化（v2.0）**：
   - 主 App 移除内置 `hook/`、NDK `jni/`（PiliPlus 桥接迁入独立 PiliPlus 插件）和 `META-INF/xposed/`，仅保留极简的 `PluginHost` 宿主能力与核心数据/检索/可视化引擎。
