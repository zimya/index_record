# 04. 插件浏览与管理产品与交互设计

为严格保持 **「原界面基本不变」**，插件浏览与管理不改变现有 `首页 / 搜索 / 统计 / 设置` 四大底部导航结构，而是自然融入「设置」体系中，提供从**发现 → 安装 → 激活引导 → 配置 → 诊断 → 更新/卸载**的全生命周期闭环。

---

## 1. 主界面集成点（零侵入原布局）

### 1.1 设置首页（`SettingsScreen`）调整
1. **顶部卡片平滑升级（`LsposedStatusCard` → `CaptureEngineStatusCard`）**：
   - **上半区（插件与接入状态总览）**：
     - 汇总展示已激活的 LSPosed 插件与原生适配应用状态（如“LSPosed (5/6 插件) 已激活”、“原生适配 (1/1) 已激活”或“LSPosed + 原生适配 (6/7) 已激活”；未激活时分别给出前往 LSPosed 或应用内开启同步的引导）。
     - 点击展开：展示各目标 App 作用域或原生接入状态（标注「已激活」/「原生已激活」/「未激活」）。
   - **下半区（Root 模式开关）**：完全保留现有位置、文案与校验逻辑。
2. **新增一级设置项（置顶或紧跟「记录设置」上方）**：
   - 标题：**插件管理**（图标：`Icons.Outlined.Extension`）
   - 副标题：动态展示“已启用 N 个插件”或带徽标提示“有 M 个插件可更新 / 1 个插件异常”。
3. **联动改造既有二级页**：
   - `RecordSettingsScreen`：自动聚合所有已启用插件声明的 `record_mode` 等记录设置，按插件分组展示。
   - `DiagnosticsSettingsScreen`：健康度卡片关联到具体插件，显示插件版本号、解析进程状态（正常/熔断）以及“重启解析服务”快捷操作。

---

## 2. 页面信息架构与导航流

进入「插件管理（`PluginManagerScreen`）」后，采用经典的 Material 3 顶部双 Tab 结构，简洁直观：

```mermaid
flowchart TD
    Settings["设置主页 (SettingsScreen)"] -->|点击「插件管理」| PM["插件管理页 (PluginManagerScreen)"]
    PM --> Tab1["Tab 1：已安装 (Installed)"]
    PM --> Tab2["Tab 2：插件市场 (Browse / Discover)"]
    PM -->|TopBar 更多菜单| RepoMgr["仓库源管理 (RepoSourcesSheet)"]
    PM -->|TopBar 按钮 / FAB| LocalInstall["本地 APK 导入侧载"]

    Tab1 -->|点击插件卡片| Detail["插件详情与配置页 (PluginDetailScreen)"]
    Tab2 -->|点击远程插件| RemoteDetail["插件预览页 (RemotePluginSheet)"]

    Detail --> Toggle["启用 / 禁用开关"]
    Detail --> ScopeGuide["LSPosed 激活引导 / 作用域检查"]
    Detail --> PluginSettings["声明式插件偏好设置"]
    Detail --> RootAuth["Root 直拉授权开关"]
    Detail --> PermAudit["权限与签名安全审计"]
    Detail --> Uninstall["卸载插件（保留本地历史数据提示）"]

    RemoteDetail -->|下载 + SHA256/签名校验| Installer["系统安装器 / Root 静默安装"]
    Installer -->|安装完成回调| Onboarding["激活引导弹窗<br/>(提示前往 LSPosed 勾选目标 App)"]
```

---

## 3. 核心页面详细交互设计

### 3.1 Tab 1：已安装插件（Installed）
- **顶部快捷区**（按需显示，平时隐藏保持整洁）：
  - **更新横幅**：检测到有插件新版本时，显示“发现 N 个插件更新” + 「全部更新」按钮。
  - **异常提醒条**：当有插件处于「未在 LSPosed 激活」或「解析服务已熔断」状态时聚合提示。
- **插件列表卡片（`InstalledPluginCard`）**：
  - **左侧**：插件图标（从插件 APK 资源零启动读取），右下角带状态圆点（绿色=已激活运行中，琥珀色=已安装未激活/未开启，灰色=已禁用，红色=解析异常/协议不兼容）。
  - **中部**：
    - 标题：插件名（如“知乎采集插件”）+ 信任标签（`官方` / `认证` / `本地`；原生适配应用额外标注 `原生`）+ 版本号 `v1.2.0`。
    - 副标题：支持的目标 App 列表与安装状态（如 `知乎 (已安装)`、`知乎++ (未安装)`）。
    - 安全警示芯片（仅异常时显示）：独立 LSPosed 插件若声明了 `INTERNET` 权限，显示橙色/红色提示标签 `联网权限`；声明 `integrationMode = "NATIVE_HOST_APP"` 的原生适配应用自身需要联网，不作为异常权限误报。
  - **右侧**：启用/禁用 `Switch` 开关（关闭后主 App 停止向其同步和调用解析，但不强制卸载 APK）。

### 3.2 插件详情与配置页（`PluginDetailScreen`）
点击任意已安装插件进入详情页，包含 5 个清晰区块：

1. **概览与操作栏**：
   - 插件图标、名称、作者、版本号、协议版本、`pluginId`、源码/主页链接。
   - 操作按钮：「立即同步」、「LSPosed」（原生适配应用则展示「打开应用」）、右上角「卸载插件」。
   - **卸载安全提示**：明确告知用户“卸载插件不会删除主 App 中已存档的浏览记录与快照”。
2. **LSPosed 激活与作用域 / 原生接入状态卡片**：
   - **LSPosed 插件**：通过绑定的插件 `IPluginParserService.getRuntimeStatus()`（由插件内 `XposedServiceHelper` 读取该插件自己的 `XposedService.scope`）精确获知是否激活及目标 App 勾选状态，提供快捷跳转「LSPosed」管理器。
   - **原生适配开源 App（`NATIVE_HOST_APP`）**：无需 LSPosed，直接展示「原生接入」区块与「原生适配 已激活」状态（若宿主 App 在 `getRuntimeStatus()` 返回 `native_active = false`，则提示用户前往该应用内开启同步）。
3. **记录与解析配置区**：
   - 根据 `plugin-manifest.json` 的 `settings` Schema 自动渲染（复用现有 `SettingsDropdownRow`、`SettingsSwitchRow` 组件风格）。
   - 修改后立即持久化到主 App 的 `plugin_prefs_<pluginId>`，并在下一次解析时下发给插件。
4. **同步与 Root 模式设置区**：
   - 显示当前采集模式（`原始报文 + 插件解析` / `标准记录直出`）及是否支持 Root 直拉。
   - 若全局已开启 Root 模式，提供单插件级开关：**「允许 Root 模式直拉队列」**（默认对官方插件开启，对第三方插件需用户显式开启；若插件声明 `rootPullSupported = false`，则灰显并说明“该插件需通过标准广播同步”）。
5. **安全与权限审计区（可折叠）**：
   - 签名证书 SHA-256 指纹（支持一键复制核对）。
   - 声明的 Android 权限列表（零权限显示绿色「无敏感权限」；若含 `INTERNET` 或危险权限则高亮警示）。
   - 声明的目标包名、图片防盗链域名与 DeepLink Scheme 清单。
   - 解析进程运行状态（上次解析耗时、连续失败次数；熔断时显示「重置熔断状态」按钮）。

### 3.3 Tab 2：插件市场 / 发现浏览（Browse）
- **顶部工具栏**：
  - 搜索框（按平台名、插件名、目标包名、作者实时过滤）。
  - 筛选标签：`全部` / `官方` / `社区` / `已安装目标 App 推荐`（**智能匹配**：根据用户手机上已安装的 App 自动置顶推荐对应的可用插件，极大降低发现成本！）。
- **插件发现卡片**：
  - 展示图标、名称、简介、支持平台标签、来源仓库标签（官方源 / 第三方源）、最新版本号、APK 大小。
  - 状态按钮：`安装` / `更新` / `已安装` / `不兼容（需升级主 App）`。
- **下载与安装流程**：
  1. 复用现有 `AppUpdateChecker` 成熟的下载引擎（支持直连 + 代理镜像加速、断点/临时文件原子重命名、进度百分比展示）。
  2. 根据设备 `Build.SUPPORTED_ABIS` 自动选择最匹配 ABI 的插件 APK（多数纯 Java/Kotlin 插件为单一 `universal` APK，仅含 Native Hook 如 PiliPlus 的插件分 ABI）。
  3. **强完整性校验**：下载完成后比对仓库索引中的 `apkSha256`；安装前（覆盖升级时）或安装后核对签名证书 `signingCertSha256`，不匹配直接中止并告警。
  4. 拉起系统安装器（`ACTION_INSTALL_PACKAGE` / `PackageInstaller`）或（在用户授权 Root 静默安装时）后台完成安装。
  5. 监听到系统 `ACTION_PACKAGE_ADDED` 后，自动刷新插件状态并弹出**「激活引导卡片」**，告知用户下一步去 LSPosed 勾选对应目标 App 即可生效。

### 3.4 仓库源管理与本地侧载
- **多仓库源支持（去中心化生态）**：
  - 默认内置 **官方插件源**（`https://github.com/nanguaguag/index_record_plugins_repo/releases/latest/download/index.json`）。
  - 用户可在「仓库源管理」中添加/启用/禁用/删除第三方社区仓库 URL（仅允许 HTTPS，调试模式下允许本地 HTTP），类似 F-Droid / Tachiyomi 扩展仓库模式。
  - 每个插件卡片明确标注所属仓库源名称，避免混淆官方与社区插件。
- **本地 APK 侧载导入**：
  - 点击右上角「从本地安装」，通过系统 SAF 文件选择器选取 `.apk` 文件。
  - 安装前主 App 预解析该 APK 的 `PackageArchiveInfo` 和 `assets/plugin-manifest.json`，向用户预览：插件名、目标包名、权限审计结果、签名指纹，确认后再拉起安装。极大方便开发者调试与小圈子分享插件！

---

## 4. 插件生命周期状态机

```mermaid
stateDiagram-v2
    [*] --> Available : 仓库索引发现
    Available --> Downloading : 用户点击安装
    Downloading --> Verifying : 下载完成
    Verifying --> Available : SHA256 校验失败
    Verifying --> Installing : 校验通过
    Installing --> InstalledPendingTrust : 第三方/侧载安装完成
    Installing --> InstalledInactive : 官方插件安装完成

    InstalledPendingTrust --> InstalledInactive : 用户确认权限与目标包
    InstalledInactive --> Active : LSPosed 已启用且勾选目标作用域
    Active --> Disabled : 用户在主 App 关闭开关
    Disabled --> Active : 用户重新启用
    Active --> CircuitOpen : 解析进程连续失败/超时 >= 3次
    CircuitOpen --> Active : 用户重置熔断 / 更新插件修复
    Active --> Incompatible : 主 App 升级导致协议不兼容
    InstalledInactive --> [*] : 卸载 APK
    Active --> [*] : 卸载 APK
    Disabled --> [*] : 卸载 APK
```

---

## 5. 插件仓库索引协议（`index.json`）

仓库源本质上是一个可托管在 GitHub Pages / Cloudflare R2 / 任意静态站点的 `index.json`（与现有 `version.json` 风格一致，零后端运维成本）：

```json
{
  "repoSchemaVersion": 1,
  "repoId": "official",
  "repoName": "小茵记录官方插件源",
  "repoDescription": "由小茵记录官方维护与审核的采集插件",
  "updatedAt": 1766400000000,
  "plugins": [
    {
      "pluginId": "com.melonhu.indexrecord.plugin.zhihu",
      "name": "知乎采集插件",
      "nameI18n": { "zh": "知乎采集插件", "en": "Zhihu Collector" },
      "summary": "支持知乎、知乎++ 的问题、回答、文章、想法与评论记录",
      "author": "melonhu",
      "trustLevel": "OFFICIAL",
      "iconUrl": "https://raw.githubusercontent.com/nanguaguag/index_record_plugins_repo/main/icons/zhihu.png",
      "homepageUrl": "https://github.com/nanguaguag/index_record_plugins_repo",
      "platforms": ["zhihu"],
      "targetPackages": [
        "com.zhihu.android",
        "com.github.zly2006.zhplus",
        "com.github.zly2006.zhplus.lite"
      ],
      "protocolVersion": 1,
      "minHostVersionCode": 100,
      "latestVersion": {
        "versionName": "1.0.0",
        "versionCode": 1,
        "releasedAt": 1766400000000,
        "changelog": "初始插件版本，支持知乎 v10.x",
        "signingCertSha256": "AA:BB:CC:...",
        "apks": [
          {
            "abi": "universal",
            "downloadUrl": "https://github.com/.../plugin-zhihu-1.0.0.apk",
            "sha256": "e3b0c442...",
            "sizeBytes": 245760
          }
        ]
      }
    }
  ]
}
```

### 5.1 协议冲突与版本治理
- **同 `pluginId` 多源去重**：若多个仓库包含同一 `pluginId`，优先匹配已安装插件的 `signingCertSha256`，防止不同仓库的同名包触发签名冲突升级失败。
- **同 `platformId` 互斥提示**：若用户尝试同时启用两个都声明 `platformId = "zhihu"` 的不同插件，主 App 弹窗提示“与已启用的『知乎官方插件』平台冲突，是否切换为新插件？”，从源头杜绝双插件重复抓包。

---

## 6. LSPosed 多模块激活体验优化

多 APK 插件架构唯一的用户体验折中在于“每装一个新插件需在 LSPosed 中激活一次”。为将该摩擦降至最低，产品侧采用 4 项组合优化：

1. **「官方精选合集包」与「单平台插件」并存**：
   - 协议天然支持**一个插件 APK 声明多个 `platforms`**（`plugin-manifest.json` 中 `platforms` 是数组！）。
   - 因此官方既可以按平台发布独立插件，也可以把最热门的平台打包成一个「官方常用合集插件 APK」，普通用户只需在 LSPosed 启用 1 个官方合集即可覆盖大部分常用平台；而小众平台、社区平台、含 NDK 的实验平台（如 PiliPlus）则按需单独安装独立插件！
2. **智能推荐（仅装你需要的）**：插件市场优先高亮手机上已安装的 App 对应插件，避免盲目安装无用插件。
3. **精确到目标包的激活检测**：每个插件利用 LibXposed `XposedServiceHelper` 自报自身的真实 `activeScopes`，主 App 清晰标出哪几个 App 还没勾选，不再让用户盲猜“为什么没抓到数据”。
4. **一键跳引导 + 清晰指引**：安装完成后给出 3 步图文/文字引导（① 打开 LSPosed → ② 启用插件并勾选建议作用域 → ③ 重启目标 App），并支持快捷跳转。
