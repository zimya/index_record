# Index Record 插件系统设计方案

> **文档状态**：已落地实现（主应用已迁移至多插件宿主架构，全部 15 个官方插件已独立维护于 [index_record_plugins_repo](https://github.com/nanguaguag/index_record_plugins_repo)）
> **适用基线**：Index Record v0.12.0+（LibXposed API 102、ObjectBox、Jetpack Compose MD3 Expressive）

## 1. 背景与目标

当前 **小茵记录（Index Record）** 采用单体架构，将 15 个平台（20 个宿主包名）的 LSPosed Hook、原生 C++ 桥接（PiliPlus）、协议解析器、平台元数据、数据持久化、全文/向量/OCR 混合检索与 Compose UI 全部打包在同一个 APK 中。随着平台数量和客户端版本迭代的增加，单体架构面临以下瓶颈：

1. **发布与适配耦合**：单个目标 App 改版导致 Hook 或解析失效，需要重新构建并发布包含 EmbeddingGemma/ML Kit/ObjectBox 的完整主 App。
2. **作用域膨胀**：主 App 静态声明全部 20+ 宿主包名到 `META-INF/xposed/scope.list`，用户即使只使用 2 个平台，也面临冗长的作用域列表与冗余 Hook 代码。
3. **社区扩展困难**：新增小众平台、第三方客户端或维护争议平台需要直接修改主仓库的 `IndexRecordModule`、`PlatformCatalog`、`ParserRegistry`、`RecordRelations`、`PlatformMetadataAdapters` 等十余处核心文件，难以开放社区生态。

本次插件化设计的核心目标是：

- **职责清晰分离**：
  - **主 App（Index Record）**：专注数据的**汇总、持久化处理、历史快照与 Diff、全文/语义/OCR 检索、统计分析与可视化展示**；**原有四大界面（首页、搜索、统计、设置）及详情页体验基本不变**。
  - **插件（Plugin）**：作为独立 LSPosed 模块 APK，负责目标 App 的 **LSPosed Hook 采集**与**平台专属报文解析**（将原始网络/内存数据转换为标准记录模型）。
- **Root 模式平滑兼容**：在多插件架构下继续保留 Root 模式单会话批量直拉队列的高速体验，并解决多插件并发锁、目录隔离、二进制编码与 Root 提权安全边界问题。
- **完整生态配套**：补齐主 App 内的**插件浏览与管理**、面向社区的**插件开发文档**以及开箱即用的**插件工程模板**。
- **简洁直接**：遵循项目核心原则，避免过度设计（如热更新虚拟机、自研脚本引擎或复杂跨进程动态加载），充分利用 Android 原生 APK 隔离与 LibXposed API 102 机制。

---

## 2. 总体架构一览

```mermaid
flowchart TB
    subgraph TargetApps["目标应用进程（被 LSPosed 注入）"]
        H1["插件 A Hook<br/>(例：知乎插件)"]
        H2["插件 B Hook<br/>(例：豆瓣插件)"]
        Q1["私有队列目录<br/>cache/index_record_queue/&lt;pluginA&gt;/"]
        Q2["私有队列目录<br/>cache/index_record_queue/&lt;pluginB&gt;/"]
        H1 -->|原子落盘 .bin/.meta| Q1
        H2 -->|原子落盘 .bin/.meta| Q2
    end

    subgraph SyncLayer["同步传输层（双通道）"]
        Normal["标准模式<br/>ACTION_SYNC 广播 → Binder PFD / ContentProvider"]
        Root["Root 模式<br/>RootQueueSyncer v2 (单 su -M 会话 tar 批拉)"]
    end

    subgraph PluginProcesses["插件独立进程（按需绑定）"]
        P1["插件 A Parser Service<br/>(AIDL: IPluginParserService)"]
        P2["插件 B Parser Service<br/>(AIDL: IPluginParserService)"]
        M1["plugin-manifest.json<br/>(平台/类型/配色/防盗链/设置)"]
    end

    subgraph MainApp["主 App (com.melonhu.indexrecord)"]
        PM["PluginManager / Registry<br/>(发现、校验、浏览、管理)"]
        DP["DataProcessor<br/>(调度解析、去重合并、快照历史)"]
        OB["ObjectBox<br/>(RawData / UniversalRecord / RecordSnapshot)"]
        Search["混合搜索引擎<br/>(FTS5 + Embedding + OCR)"]
        UI["原有主界面（基本不变）<br/>首页 / 搜索 / 统计 / 详情 / 设置(+插件管理)"]
    end

    Q1 --> Normal
    Q2 --> Normal
    Q1 -.->|跳过宿主唤醒| Root
    Q2 -.->|跳过宿主唤醒| Root

    Normal --> OB
    Root --> OB

    OB --> DP
    DP <-->|AIDL 原始报文 → 标准记录| P1
    DP <-->|AIDL 原始报文 → 标准记录| P2
    DP --> OB
    OB --> Search
    OB --> UI

    M1 --> PM
    PM --> UI
    PM --> Normal
    PM --> Root
    PM --> DP
```

---

## 3. 文档目录索引

| 文档 | 内容摘要 |
|---|---|
| [01-architecture.md](./01-architecture.md) | **总体架构设计**：插件形态选型 ADR（独立 APK vs 动态 DEX）、主 App 与插件职责边界、双轨采集管线、主 App 核心子系统动态化改造清单、原界面保持不变策略与现有 15 平台渐进迁移路线。 |
| [02-protocol-and-sdk.md](./02-protocol-and-sdk.md) | **协议与 SDK 规范**：插件发现机制、`plugin-manifest.json` 完整 Schema、队列存储协议 v2、同步传输协议、`IPluginParserService` AIDL 协议、标准记录与元数据契约（`std.*`）、安全与权限审计模型、`indexrecord-plugin-sdk` 分包规划。 |
| [03-root-mode-compatibility.md](./03-root-mode-compatibility.md) | **Root 模式兼容性专项分析**：基于现有 `RootQueueSyncer` 源码深度拆解 7 大兼容与安全问题（动态目标包注入防御、多插件目录与 `.sync.lock` 冲突、`beforeSync` 绕过、二进制编码解耦、诊断漏斗补齐、多用户边界、Symlink 越权攻击），给出 v2 改造方案与降级策略。 |
| [04-plugin-browser-and-manager.md](./04-plugin-browser-and-manager.md) | **插件浏览与管理设计**：零侵入入口布局、已安装管理/插件详情/插件市场/仓库源/本地侧载完整交互设计、插件生命周期状态机、去中心化仓库 `index.json` 协议、LSPosed 激活引导优化。 |
| [05-developer-guide.md](./05-developer-guide.md) | **插件开发文档（草案）**：面向社区开发者的端到端指南，涵盖环境配置、Manifest 编写、Hook 采集开发、Parser 服务开发、标准元数据与关系映射、本地 ADB 与单元测试调试、安全与发布规范。 |
| [06-plugin-template-spec.md](./06-plugin-template-spec.md) | **插件工程模板规范**：独立模板仓库 `index-record-plugin-template` 的目录结构、完整配置与代码骨架蓝图（Gradle、Manifest、Xposed 配置、Hook、Parser、单元测试、CI 自动构建与索引生成）。 |

---

## 4. 实现状态与演进路线

已完成全部 4 个阶段落地并经实机验证：

1. **Phase 1：抽象底座与协议就绪（已完成）**
   - 已引入 `DynamicPlatformRegistry`、`PluginDiscoveryManager`、`PluginPreferencesStore`、`CaptureQueue` v2 及 `RootQueueSyncer` v2（含多插件隔离队列、UID 校验与 Symlink 防护）。
   - 已独立维护插件 SDK（`:sdk:plugin-api`、`:sdk:plugin-hook-core`、`:sdk:plugin-parser-core`、`:sdk:plugin-testing`）。
2. **Phase 2：插件运行时与管理界面（已完成）**
   - 已实现 `PluginParserClient`（优先隔离 `PathClassLoader` 快速解析以绕过 HyperOS/MIUI `WakePathChecker` 拦截，并保留 AIDL 回退与熔断器）、主进程 `XposedService` + Hook 被动心跳 + Root 队列目录探测。
   - 已完成 MD3 Expressive 风格的插件管理页、插件市场（官方源 `https://github.com/nanguaguag/index_record_plugins_repo/releases/latest/download/index.json`）与插件详情页。
3. **Phase 3：15 个官方插件独立拆分（已完成）**
   - 全部 15 个平台已拆分为独立 APK（统一命名为「XX记录插件」，配套统一风格图标），托管于 [nanguaguag/index_record_plugins_repo](https://github.com/nanguaguag/index_record_plugins_repo)，通过 GitHub Actions 统一测试、零 `INTERNET` 权限审计并发布 Release 与 `index.json`。
4. **Phase 4：主 App 纯净化（已完成）**
   - 主 App 已移除内置 Hook、Parser、NDK 代码及 Xposed 模块声明，转型为纯粹的本地社交阅读档案馆与插件宿主。
5. **Phase 5：UI、路由、查询与持久化深度解耦（已完成）**
   - **四大通用详情原型与展示解耦**：去平台化泛化 `STANDARD`、`SUBJECT_COLLECTION`、`QA_QUESTION`、`FORUM_THREAD` 详情页；首页连续折叠卡统一收口为 `RecordGroupCard`；列表徽章配色由 Manifest `badgeBgColor`/`badgeTextColor` 驱动；元数据展示全面优先读取 `_std`。
   - **路由与图谱查询解耦**：`DetailOverlayHost` 完全由 `DynamicPlatformRegistry.layoutTemplateFor` 驱动；`UniversalRecord` 新增可空索引列 `canonicalId`/`rootId`/`relationKind`，由统一 `RecordGraphRepository` 支撑四类图谱查询。
   - **持久化与历史兼容解耦**：新增声明式 `mergePolicy`、`bodyComplete`、增强型 `PluginRecordPatchDto` 与平台无关 `DeferredVisitCorrelator`；全部历史老库兼容回退隔离于 `legacy/LegacyRecordCompat.kt`。
   - **全部 15 个官方插件全量适配**：15 个官方插件已逐一升级输出完整声明式 `_std` 元数据、关系索引、合并策略、跨记录 Patch 与 Manifest 字段。
