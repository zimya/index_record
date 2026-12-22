# 03. Root 模式与多插件架构兼容性专项分析

> **核心结论**：**完全兼容，但不可直接复用现有单体 `RootQueueSyncer`，必须完成 6 项协议与安全改造，并对 2 类特殊边界提供显式降级/约束机制。**

---

## 1. 现状复盘：单体版 Root 模式的工作原理

根据现有源码 `app/src/main/java/com/melonhu/indexrecord/sync/RootQueueSyncer.kt`、`HomeSyncCoordinator.kt` 与 `CaptureQueue.java`，当前 Root 模式的工作链路非常精炼高效：

1. **单交互式 `su -M` 会话**：避免为每个目标 App 反复 fork `su` 进程，单次刷新在几十毫秒内扫完全部宿主目录。
2. **三阶段协议**：
   - **Phase 1（扫描 + 锁检测）**：遍历静态常量 `PlatformCatalog.hostPackages`，定位存在 `$DATA_ROOT/$pkg/cache/index_record_queue/*.meta` 的包，批量 `stat -c '%d %i %n'` 各 `.sync.lock` 并读取 `/proc/locks`，跳过正在通过标准 Binder/Provider 通道同步的宿主。
   - **Phase 2（单流 `tar` 批拉）**：对所有未加锁宿主的成对 `.meta` + `.bin` 用 `tar -cf - -C "$DATA_ROOT" -T -` 打包为单个字节流，经 `TarStreamReader` 边读边按批次（25 条或 1MB）调用 `RawPayloadCodec.encode()` 写入 ObjectBox `RawData` 表。
   - **Phase 3（二次锁校验 + 安全删除）**：重新检查 `/proc/locks`，仅对仍未加锁的已提交条目**先删 `.meta` 再删 `.bin`**。
3. **自动回退**：若 `su` 不可用或被拒，返回 `SyncResult.RootUnavailable`，`HomeSyncCoordinator` 自动回退到 `ACTION_SYNC` 广播同步。

---

## 2. 总体兼容性判定矩阵

多插件架构（独立 LSPosed 模块 APK）的核心工作方式仍然是：**插件 Hook 运行在目标 App 进程内，将捕获数据原子写入目标 App 的私有缓存目录**。因为 Root 模式的本质是**主 App 凭借 `uid=0` 直接读取目标 App 的缓存文件队列，绕过唤醒宿主进程和 Binder/Provider IPC**，它与“代码位于 1 个 APK 还是 N 个插件 APK”在底层机制上**天然正交、完全兼容**。

但在多插件生态下，以下几个单体假设会被打破，需逐项改造：

| 维度 | 兼容性 | 核心冲突 / 风险点 | 改造策略 |
|---|---|---|---|
| **1. 动态目标包名发现** | ⚠️ 需改造 | 现网硬编码 `PlatformCatalog.hostPackages` | 改为从 `DynamicPlatformRegistry` 汇总已启用且获 Root 授权插件的 `(pkg, pluginId)` 清单 |
| **2. 同目标 App 多插件并存** | ❌ 现网不兼容 → ✅ 改造后兼容 | 共用 `index_record_queue/` 会导致 `.sync.lock` 锁冲突、文件串扰与无法路由 Parser | **目录按 `<pluginId>` 隔离** + `.meta` v2（第 5 行写入 `pluginId`） |
| **3. 宿主侧 `beforeSync` / `payloadFilter`** | ⚠️ 语义差异 | Root 模式不唤醒宿主，会绕过类似 Reddit 的宿主侧同步前清洗回调 | 确立「落盘即就绪」原则 + Manifest `rootPullSupported` 按插件自动降级 |
| **4. 任意二进制报文编码** | ❌ 现网不兼容 → ✅ 改造后兼容 | `RawPayloadCodec` 硬编码仅对 `tieba` 做 Base64，新插件 Protobuf/gRPC 会 UTF-8 乱码损坏 | 依据 `.meta` 第 3 行 `contentType` 与字节检测通用编码，彻底移除平台硬编码 |
| **5. 诊断漏斗（`HookCounters`）** | ⚠️ 现网已缺失 → ✅ 改造后补齐 | 宿主在 Root 模式下拿不到 `syncBinder`，导致命中/拒收计数永远无法上报 | 在 `<pluginId>/` 目录原子落盘 `.counters.json`，Root 会话顺带拉取 |
| **6. Root 提权安全边界（Confused Deputy / Symlink）** | ❌ 高危风险 → ✅ 改造后可控 | 恶意第三方插件可能伪造敏感 `targetPackage` 或在队列目录放软链接，诱导主 App 以 `uid=0` 窃取目标 App 隐私文件 | 强正则校验 + 系统包黑名单 + 用户授权确认 + **禁止跟随软链接 (`[ ! -L ]` & 校验)** |
| **7. 多用户 / 双开分身目录** | ⚠️ 受限兼容 | 现网仅取主 App 同 UserId 的 `$DATA_ROOT`（`/data/user/0`） | 默认保持同用户以守住隐私边界；后续可按需支持显式开启多用户扫描 |

---

## 3. 七大关键冲突与安全边界深度拆解

### 3.1 冲突 1：硬编码包名 → 动态聚合与防命令注入

- **现状**：`RootQueueSyncer.kt:102` 写死 `packages = PlatformCatalog.hostPackages`。
- **问题**：第三方插件动态声明的 `targetPackages` 属于不可信外部输入；若直接拼入 `su` Shell 脚本，哪怕存在一处未校验的特殊字符或路径片段（如 `../`），就会构成 Root 级命令注入或任意目录访问。
- **方案**：
  1. 定义扫描目标对象 `RootScanTarget(pkg: String, pluginId: String)`，仅收集满足以下全部条件的条目：
     - 插件处于 `ENABLED` 状态；
     - 插件 Manifest `capabilities.rootPullSupported == true`；
     - 用户已对该插件授权「允许 Root 模式直拉」（官方签名插件默认允许，第三方插件首次启用时显式确认）；
     - `pkg` 在本机已安装（经 `PackageManager` 核实）。
  2. 双重严格正则校验：
     - `pkg` 必须匹配 `^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$`（排除 `..`、`/`、空白及任何 Shell 元字符）；
     - `pluginId` 必须匹配 `^[a-z][a-z0-9._-]{2,63}$` 且不包含 `..`。
  3. 仍沿用 `shellQuote()` 单引号转义 + Kotlin 侧严格路径前缀白名单校验 `parseQueuePath()`。

### 3.2 冲突 2：多插件同目标 App 队列隔离与 `.sync.lock` 并发锁

- **场景**：用户同时启用了针对同一宿主 App 的两个插件（例如社区同时提供“Bilibili 视频/专栏插件”和“Bilibili 直播弹幕插件”，或迁移期内置模块与外部插件同时存在）。
- **现网缺陷**：
  - 所有插件共用 `/data/user/0/<pkg>/cache/index_record_queue/` 时：
    1. 同一 JVM 进程内两个插件实例尝试对同一个 `.sync.lock` 调用 `FileChannel.tryLock()`，会直接抛出 `OverlappingFileLockException`；
    2. `RootQueueSyncer` 无法通过目录判断某条 `.meta` 属于哪个插件，导致拉回 `RawData` 后无法路由给对应的 `IPluginParserService`。
- **方案**：
  - 队列路径升级为：`$DATA_ROOT/<pkg>/cache/index_record_queue/<pluginId>/`。
  - 每个 `<pluginId>` 目录拥有**独立的 `.sync.lock`**，跨插件零锁竞争。
  - `RootQueueSyncer` Phase 1/2/3 的遍历单位从 `pkg` 升级为 `pkg/pluginId` 二元组：
    - `tar` 归档中的相对路径格式为：`<pkg>/cache/index_record_queue/<pluginId>/<token>.{meta,bin}`（5 段路径）；
    - 解析 `.meta` 时优先校验第 5 行 `<pluginId>` 与目录名 `<pluginId>` 完全一致，**不一致则视为非法/伪造条目直接丢弃**！
  - **过渡期兼容**：仅对“内置遗留模块”保留扫描 4 段旧路径 `<pkg>/cache/index_record_queue/<token>.{meta,bin}` 的逻辑，新插件强制走 5 段隔离路径。

### 3.3 冲突 3：宿主侧 `beforeSync` / `payloadFilter` 被 Root 模式绕过

- **现网案例**：`RedditHook.java:55-56` 注册了 `client.setBeforeSync(() -> prepareQueue(context))` 和 `client.setPayloadFilter(this::sanitizeQueuedPayload)`，在收到同步广播上传前扫描整队列并剔除广告。
- **冲突本质**：Root 模式完全不唤醒目标 App 进程，因此目标进程内注册的 `beforeSync` 和 `payloadFilter` **永远不会被触发**！
  - 现有 Reddit 在主 App 侧 `CaptureProcessing.prepare()` 中冗余实现了一套广告过滤才得以正常工作；但若第三方插件不知情，把关键预处理放进 `beforeSync`，在用户开启 Root 模式后就会出现静默数据异常。
- **方案（规范约束 + 优雅降级）**：
  1. **SDK 强约定（Commit-Ready 原则）**：在插件开发文档与 SDK 中明确规定——凡是调用 `enqueue()` 提交并生成 `.meta` 的数据，必须是**自包含、可被 Root 模式直接拉走并由 Parser 独立解析的**。任何清洗、过滤逻辑要么在 `enqueue()` 之前完成，要么放在 `IPluginParserService.prepareBatch()` / `parseBatch()` 中完成；SDK v2 **不鼓励甚至废弃**在宿主侧使用 `payloadFilter`。
  2. **混合调度降级（Hybrid Sync）**：
     - 插件 Manifest 提供 `capabilities.rootPullSupported: Boolean`（默认 `true`）。
     - 若某极特殊插件确实依赖唤醒宿主实时执行逻辑，可将其声明为 `false`。
     - 当用户开启 Root 模式时，`HomeSyncCoordinator` 执行**分流同步**：
       - 对所有 `rootPullSupported = true` 的插件 → 走单个 `su -M` 会话极速直拉（覆盖 99% 插件）；
       - 仅对 `rootPullSupported = false` 的极少数插件的目标包 → 补充发送定向 `ACTION_SYNC` 广播走 Binder/Provider 通道。
     - 两者无缝互补，互不阻塞！

### 3.4 冲突 4：二进制载荷编码解耦（废弃 `RawPayloadCodec` 硬编码）

- **现网缺陷**：`RawPayloadCodec.kt:10` 写死 `if (PlatformCatalog.platformForPackage(hostApp) == "tieba") base64 else utf8`。
- **问题**：多插件生态中，任何新插件都可能采集 Protobuf（如贴吧、B站 gRPC、Telegram、Discord 等）、MessagePack 或加密二进制帧。若 `RootQueueSyncer` 把它们按 `String(bytes, UTF_8)` 强转，非法字节会被替换为 `U+FFFD` 造成不可逆的数据损毁。
- **方案**：
  - `RawData` 实体新增 `pluginId: String`、`contentType: String`、`payloadEncoding: String`（`"utf8"` 或 `"base64"`；或更优地，大于 64KB 或二进制载荷直接落主 App 私有 Blob 目录 `files/raw_blobs/<id>.bin`，避免 ObjectBox 巨型 String 导致 OOM）。
  - `RootQueueSyncer` 提交批次时，完全根据 `.meta` 第 3 行 `contentType`（以及快速 UTF-8 合法性校验）决定无损存储方式，彻底消除平台名硬编码。

### 3.5 冲突 5：诊断漏斗（`HookCounters`）在 Root 模式下的补齐

- **现网盲区**：在 `HookCaptureClient.java:169`，`flushCountersIfDue()` 仅在 `syncBinder != null` 时上报命中数/拒收数。**在 Root 模式下，宿主从未收到同步广播，`syncBinder` 始终为 `null`，导致诊断中心看不到 Hook 层的命中与拒收统计！**
- **方案**：
  - 插件 SDK 在 `<pluginId>/` 目录中每间隔 60 秒（或每满 50 次命中）以原子方式（`.counters.json.tmp` → `rename` → `.counters.json`）追加/更新一份极轻量的诊断计数快照（如 `diag_<ts>_<uuid>.meta` 或 `.counters.json`）。
  - 若采用专用的 `diag_<ts>_<uuid>.meta`（其 URL 为 `index-record-diag://funnel`，体积 < 500 字节），**`RootQueueSyncer` 无需任何特殊文件逻辑**，就会像普通条目一样把它 `tar` 拉回来、交给 `DiagnosticsRecorder.recordFrame()` 消费并删除！
  - 这样在非 Root 模式和 Root 模式下，所有插件的采集漏斗（命中 → 拒收 → 入队 → 送达 → 解析 → 入库）100% 完整一致！

### 3.6 冲突 6：Root 提权安全威胁模型与防御（极其重要！）

在单体架构下，主 App 用 `su -M` 读取哪些目录完全由主 App 开发者自己编译写死。而在多插件架构下，**主 App 持有 `uid=0` 权限，第三方插件控制了“要扫哪个包”以及“目标 App 进程里往队列目录写了什么文件”**，这引入了经典的安全威胁：

#### 威胁 A：借刀杀人（Confused Deputy）探测敏感应用
- **攻击手法**：恶意第三方插件在 `plugin-manifest.json` 中声称自己是“微信插件”或声明 `targetPackages: ["com.android.providers.settings"]`，企图让主 App 扫描高敏应用目录。
- **防御措施**：
  1. **系统高危包硬黑名单**：主 App 禁止任何插件对 `android`、`system`、`com.android.systemui`、`com.android.providers.*`、`com.android.settings`、`com.google.android.gms`、Root 管理器包名以及主 App 自身包名执行 Root 扫描。
  2. **用户显式授权展示**：第三方插件首次启用时，弹窗清晰列出其申请监控的 `targetPackages`（展示应用图标 + 名称 + 包名），用户确认后才允许纳入同步与 Root 扫描白名单；若插件升级版本新增了 `targetPackages`，自动重置授权并提示用户重新确认！

#### 威胁 B：符号链接越权读取（Symlink Traversal Attack）
- **攻击手法**：恶意插件被用户在某目标 App（如 App X）中激活后，在目标 App 进程里向 `/data/user/0/com.app.x/cache/index_record_queue/<maliciousPluginId>/` 下创建一个符号链接 `123_abc.bin -> /data/user/0/com.app.x/databases/cookies.db`（甚至指向 `/data/adb/...` 或其他 App 的隐私文件！）。如果主 App 的 `su -M` 会话用 `tar -h` 或未检查软链接就读取，就会以 `uid=0` 越权把系统任意文件读入 `RawData`，再在调用该恶意插件的 `parseBatch()` 时把敏感文件内容**原封不动地喂回给恶意插件**！
- **防御措施（强制落入 `RootQueueSyncer` v2 Shell 协议）**：
  1. **严格校验常规文件且非软链接**：
     - 校验队列目录路径每一级（`cache`、`index_record_queue`、`<pluginId>`）均**不是软链接**（`[ ! -L ... ]`）；
     - 校验每个 `.meta` 和 `.bin` 文件必须同时满足 **`[ -f "$f" ] && [ ! -L "$f" ]`**，且校验文件的所有者 UID（`stat -c '%u'`）必须等于目标 App 的 UID（经 `PackageManager.getApplicationInfo(pkg).uid` 提前获取，**这一步直接彻底封死跨 App / 越权系统文件硬链接或软链接读取！**）；
  2. **关闭 `tar` 跟随软链接**：严格使用默认不跟随软链接的 `tar -cf -`（禁止 `-h`/`--dereference`），并在 `TarStreamReader` 中二次校验 Tar Header 的 `typeflag` **必须为普通文件 `'0'` 或 `'\0'`**，拒绝任何 `'2'` (symlink) / `'1'` (hardlink) 条目！
  3. **单文件大小上限**：在 Shell 侧与 `TarStreamReader` 侧限制单个 `.bin` 不超过 16MB、`.meta` 不超过 64KB，防止磁盘炸弹或内存 OOM。

### 3.7 冲突 7：多用户 / 工作空间 / 双开分身边界
- 当前 `RootQueueSyncer` 使用 `File(context.applicationInfo.dataDir).parentFile`（主用户为 `/data/user/0`），不支持跨 Android UserId（如 `/data/user/10` 或 `/data/user/999`）的宿主。
- 多插件架构下默认保持**仅扫描当前用户空间**，原因有三：① 避免意外读取工作资料/隐私空间敏感数据；② 与非 Root 模式的同用户广播语义保持一致；③ `PackageManager` 校验目标包 UID 简单直接。若未来确实需要双开支持，可作为高级实验选项单独增加“受信任的额外 UserId 列表”，不作为默认行为。

---

## 4. `RootQueueSyncer` v2 交互协议设计

改造后的单次 `su -M` 会话流程如下（依然保持单进程、单流、低延迟）：

```mermaid
sequenceDiagram
    participant App as 主 App (HomeSyncCoordinator)
    participant Reg as DynamicPlatformRegistry
    participant SU as RootQueueSyncer v2 (su -M)
    participant FS as /data/user/0/<pkg>/cache/index_record_queue/<pluginId>
    participant DB as ObjectBox (RawData)

    App->>Reg: 获取所有启用插件的 RootScanTarget(pkg, pluginId, expectedUid)
    App->>SU: 启动单个 su -M 会话
    Note over SU,FS: Phase 1: 批量扫描非空 (pkg, pluginId) 目录<br/>校验目录非 symlink + stat .sync.lock + 读 /proc/locks
    SU-->>App: 返回未加锁的合格目标列表
    Note over SU,FS: Phase 2: 遍历 .meta/.bin<br/>强校验 [ -f ] && [ ! -L ] && uid == expectedUid && size <= 16MB<br/>单流 tar -cf - 输出
    SU-->>App: TarStreamReader 流式解析 (校验 typeflag=='0' & meta.pluginId==dir.pluginId)
    App->>DB: 按批次写入 RawData (含 pluginId, contentType, 无损编码)
    Note over SU,FS: Phase 3: 二次检查 /proc/locks<br/>对已提交条目先删 .meta 再删 .bin
    SU-->>App: IR_DELETED + exit
    App->>App: 若存在 rootPullSupported=false 的插件，对其定向补发 ACTION_SYNC 广播
```

### Phase 1 & Phase 2 关键 Shell 安全片段示意

```sh
# 传入参数格式为经过严格正则校验的 "pkg:pluginId:expectedUid" 列表
for spec in $TARGETS; do
  pkg="${spec%%:*}"
  rest="${spec#*:}"
  pid="${rest%%:*}"
  euid="${rest#*:}"

  cdir="$DATA_ROOT/$pkg/cache"
  qroot="$cdir/$QDIR"
  d="$qroot/$pid"

  # 1. 拒绝任意一级为软链接，彻底堵死目录替换攻击
  [ -d "$d" ] && [ ! -L "$cdir" ] && [ ! -L "$qroot" ] && [ ! -L "$d" ] || continue

  for m in "$d"/*.meta; do
    [ -f "$m" ] && [ ! -L "$m" ] || continue
    b="${m%.meta}.bin"
    [ -f "$b" ] && [ ! -L "$b" ] || continue

    # 2. 校验文件属主 UID == 目标 App UID（防硬链接/Root 提权越权读）
    muid=$(stat -c '%u' "$m" 2>/dev/null) || continue
    buid=$(stat -c '%u' "$b" 2>/dev/null) || continue
    [ "$muid" = "$euid" ] && [ "$buid" = "$euid" ] || continue

    echo "$pkg/cache/$QDIR/$pid/${m##*/}"
    echo "$pkg/cache/$QDIR/$pid/${b##*/}"
  done
done
```

> **性能评估**：单条 `stat` 仅在确实存在待同步文件的目录中执行，若用单次批量 `stat -c '%u %s %n' "$d"/*.meta "$d"/*.bin` 在 Kotlin 侧解析，整个 Phase 2 甚至不增加额外子进程开销，维持几十毫秒级吞吐。

---

## 5. 额外协同：Root 模式对多插件管理的正向赋能

虽然插件系统的核心功能**完全不依赖 Root**（普通无 Root + LSPatch/LSPosed 环境也可正常通过标准 `PackageInstaller` 安装并通过广播/Binder 同步），但当用户开启了 Root 模式时，可额外解锁两项平滑体验提升（均设计为可选增强，无 Root 时优雅退化）：

1. **一键静默安装/批量更新插件**：在「插件管理」页点击“全部更新”时，普通模式需要系统安装器逐个弹窗确认；Root 模式下可选择通过 `pm install -r` 后台静默更新已信任仓库的官方/认证插件，大幅减轻多插件维护负担。
2. **更精准的宿主状态检测**：在部分强隔离 ROM 上辅助读取目标 App 安装状态与队列积压文件数，在「插件详情」与「诊断中心」实时展示当前队列待拉取条数。

---

## 6. 小结

- **结论明确**：**Root 模式与多插件架构完全兼容**。多插件下单个 `su -M` 会话依然具备比“唤醒 N 个目标 App 进程走 Binder 同步”显著更高的吞吐和更低的电量/内存开销。
- **落地前提**：必须同步实施 **队列按 `pluginId` 目录隔离**、**基于 `contentType` 的无损二进制编码**、**`rootPullSupported` 分流降级**、**文件化诊断帧** 以及 **防 Symlink / UID 属主校验 / 目标包授权确认** 五项改造，确保在开放多插件生态的同时不引入提权安全漏洞。
