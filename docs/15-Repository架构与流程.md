# 15. Repository 架构与流程

## 1. 当前结论

Repository 是当前工程的数据聚合入口：

- 接口名是 `AppRepository`
- 生产实现是 `RealAppRepository`，代理到 3 个 DataSource（remote / local / system）
- 测试通过实现 `AppRepository` 接口的 fake 提供可控行为，仓库不再保留独立的 `FakeAppRepository`

**统一数据入口已经成立，生产入口为 `RealAppRepository`；远端目录已有 HTTP/条件请求缓存/本地缓存/raw 资源回退链路，默认配置仍使用示例地址，待替换为真实 API。**

---

## 2. Repository 架构图

```mermaid
flowchart TD
    AM[AppManager] --> REPO[AppRepository]
    DM[DownloadManager] --> REPO
    IM[InstallManager] --> REPO
    UM[UpgradeManager] --> REPO
    PC[PolicyCenter] --> LOCAL[AppLocalDataSource]

    REPO --> REMOTE[AppRemoteDataSource]
    REPO --> LOCAL
    REPO --> SYSTEM[AppSystemDataSource]

    LOCAL --> FACADE[JsonBackedLocalStoreFacade]
    LOCAL --> VSTORE[VersionedJsonStore]
    SYSTEM --> PKGMGR[PackageManager]
    REMOTE --> CATALOG[HTTP Catalog + Cache + raw fallback]
```

---

## 3. Repository 核心关系图

```mermaid
classDiagram

class AppRepository {
    +getHomeApps()
    +getAppDetail(appId)
    +getInstalledApps()
    +markInstalled(appId)
    +isInstalled(appId)
    +saveDownloadedApk(appId, apkPath)
    +getDownloadedApk(appId)
    +clearDownloadedApk(appId)
    +getUpgradeInfo(appId)
    +stageUpgrade(appId, versionName)
    +peekStagedUpgradeVersion(appId)
    +saveDownloadTask(record)
    +getDownloadTask(appId)
    +getAllDownloadTasks()
    +removeDownloadTask(appId)
    +saveDownloadSegments(appId, segments)
    +getDownloadSegments(appId)
    +getOrCreateDownloadFile(appId)
    +getDownloadPreferences()
    +saveDownloadPreferences(preferences)
    +getPolicySettings()
    +openApp(packageName)
}

class RealAppRepository
class AppRemoteDataSource
class AppLocalDataSource
class AppSystemDataSource

AppRepository <|.. RealAppRepository
RealAppRepository --> AppRemoteDataSource
RealAppRepository --> AppLocalDataSource
RealAppRepository --> AppSystemDataSource
```

---

## 4. 下载任务持久化流程图

```mermaid
sequenceDiagram
    participant DM as DownloadManager
    participant REPO as RealAppRepository
    participant LOCAL as AppLocalDataSource
    participant FACADE as JsonBackedLocalStoreFacade

    DM->>REPO: saveDownloadTask(record)
    REPO->>LOCAL: saveDownloadTask(record)
    LOCAL->>FACADE: saveDownloadTask(entity)
    FACADE-->>LOCAL: success
    LOCAL-->>REPO: success
    REPO-->>DM: success
```

---

## 5. 冷启动恢复读取流程图

```mermaid
sequenceDiagram
    participant APP as AppContainer
    participant DM as DownloadManager
    participant REPO as RealAppRepository
    participant LOCAL as AppLocalDataSource
    participant FACADE as JsonBackedLocalStoreFacade

    APP->>DM: initialize()
    DM->>REPO: getAllDownloadTasks()
    REPO->>LOCAL: getAllDownloadTasks()
    LOCAL->>FACADE: getAllDownloadTasks()
    LOCAL-->>REPO: task records
    REPO-->>DM: tasks
    DM->>DM: normalizeRecoveredTask()
```

---

## 6. Repository 职责说明

### 6.1 `AppRepository`

负责：

- 对业务模块提供统一数据入口
- 屏蔽 remote / local / system 三类来源差异

### 6.2 `RealAppRepository`（生产实现）

负责：

- 聚合远端、本地、系统数据源
- 用统一接口向业务层提供应用、任务、偏好、策略、升级信息
- 无额外延迟，直接代理到各 DataSource

### 6.3 测试替身（接口级 fake）

负责：

- 由测试自行实现 `AppRepository` 接口，提供可控延迟与失败场景
- 不进入生产依赖装配；仓库不再保留独立的 `FakeAppRepository`

### 6.4 `AppSystemDataSource`（已真实化）

负责：

- `openApp()` — 通过 PackageManager.getLaunchIntentForPackage 启动应用
- `isPackageInstalled()` — 查询包是否已安装
- `getInstalledVersion()` — 获取已安装版本号
- `queryInstalledApps()` — 批量查询已安装应用

### 6.5 `AppRemoteDataSource`

负责：

- 提供首页应用列表、应用详情、升级信息
- 通过远端目录、条件请求缓存、本地缓存和 raw 资源回退提供目录数据
- 解析 `versionCode` 和 `signerCertificateSha256`，并通过 `AppCatalogValidator` 校验标识、版本、签名格式及重复项
- 目录信任元数据由 `AppCatalogTrustPolicy` 控制：生产 / 测试 / 开发环境用 `STRICT`（Android 条目必须有正数 `versionCode` 与至少一个签名摘要），仅 Debug+LOCAL_SIM 用 `RELAXED`
- 可见目录的内存缓存以「请求指纹（endpoint + headers，含灰度头）+ 数据来源」为键：远端结果缓存 30s，磁盘缓存 / 内置资源降级结果只缓存 3s，指纹不匹配立即失效
- 任一目录条目非法时拒绝整份来源，让 `ResilientAppCatalogSource` 继续走缓存或 raw 回退，避免产生不完整目录
- 默认配置仍是示例地址和内置目录，待外部后端替换为真实 API

---

## 7. 后续演进建议

1. 接入提供正数 `versionCode`、签名证书 SHA-256、鉴权、灰度头和错误码约定的真实后端目录 API
2. 用真实 APK CDN、checksum 和灰度策略替换示例下载源
3. 评估 Room / SQLite 替代 JSON 存储
4. 增加同步和冲突策略
