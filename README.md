# SPW Navidrome 曲库连接器

把 **Navidrome** 的曲库写进 **Salt Player for Windows（椒盐音乐）** 的原生音乐库：歌曲、专辑、艺术家、曲风、歌单都出现在宿主自己的页面里，用宿主原生播放器播放，并把正在播放、播放记录、歌单改动同步回 Navidrome。

非官方第三方插件，与 Salt Player、Navidrome 无隶属关系。

## 安装

两种来源任选其一：Steam 创意工坊订阅，或本地导入 `.spmod`。

- **Steam 创意工坊**：订阅后打开 设置 → 创意工坊 → 模组管理，下载完成后**手动启用**。
- **本地导入**：从 [Releases](https://github.com/syc0000000/spw-navidrome-connector/releases) 下载
  `plugin-com.nbbnbb.spw.navidrome-<版本>.spmod`（就是 ZIP），在宿主「创意工坊 → 模组管理 → 导入模组」里选它；
  或宿主完全退出后执行 `pwsh -File tools/install.ps1 -Force`。

启用时勾选两项权限（**允许修改应用行为与界面**、**允许读取曲库**），然后打开模组的「配置」：
一页表单里填服务器地址（如 `https://music.example.com`，不要加 `/rest`）、用户名、密码，
点「确定」即校验连接并登录。密码用 Windows DPAPI 加密保存；已保存过凭据时密码留空表示沿用。

> 本地导入与 Steam 订阅用同一插件 ID 时，宿主会提示来源冲突并把两者都停用——二选一。

### 适用范围

- Windows 桌面版 Salt Player（Steam 渠道），在 **1.20.0** 上验证。
- 插件 Hook 了宿主内部方法（播放取流拦截器、歌曲列表行封面、刷新自愈、配置页表单），
  **其他播放器版本可能失效**；失效时插件会降级（部分能力不可用），不动宿主原有数据。
- 需要一个可访问的 Navidrome 服务器（Subsonic / OpenSubsonic 接口）。

### 权限用途

| 权限 | 用途 |
| --- | --- |
| `class-transform`（允许修改应用行为与界面） | 注册四个官方 Hook：播放取流拦截器、歌曲列表行封面、刷新自愈、配置页表单 |
| `library-read`（允许读取曲库） | 读取宿主曲库与当前播放曲目 |

插件会往宿主音乐库写入 `id` 以 `nd-` / `nd-pl-` 开头的行（写前自动备份 `spw.db` 到插件数据目录），
并在本地起一个 `127.0.0.1` 回环流服务用于取流与封面；「维护 → 撤销」可一键删掉这些行。
账号密码只存在本机（Windows 当前用户 DPAPI），不上传任何第三方。

## 功能

| 能力 | 说明 |
| --- | --- |
| 原生曲库 | 曲目写进宿主 `Track`/`Album`/`Artist`/`Genre`/`TrackArtist`（及歌单三表），歌曲/专辑/艺术家/曲风/统计全部原生 |
| 原生播放 | `Track.path` 指向插件的本地回环流（`http://127.0.0.1:45330/nd/<songId>`），由宿主自带的 HTTP Range 取流器播放，可拖动 |
| 封面 | 三条路径：①**播放页/播放条封面与歌词**——登记宿主自带的 `CastMediaRegistry`（按媒体项 id 索引 `coverUrl`），宿主自己 HTTP 拉 `/cover/<songId>`；②**歌曲列表行封面**——Hook `DesktopAudioCoverFetcher$Factory.create`，把返回取流器的 `readCover` 换成我们的 lambda，宿主自己的 Coil 管线照常解码/缩放/写缓存；③**专辑/艺术家网格**——`Album.cover`/`Artist.cover` 指向「最小 FLAC + PICTURE」封面桩（宿主只认本地 file URI 的内嵌图） |
| 歌词 | 通过官方 `PlaybackExtensionPoint` 歌词钩子提供 Navidrome 的结构化歌词（转 LRC） |
| 正在播放 | 播放状态变化时上报 `scrobble?submission=false` |
| 播放记录 | 有效收听达到「时长一半或 4 分钟取小者」计一次，上报 `scrobble?submission=true`；同步时把 Navidrome 的播放次数导入曲库 |
| 歌单 | Navidrome 歌单 → 宿主歌单；宿主侧对插件歌单的改动会在下次同步回推 Navidrome |
| 配置页 | 一页原生表单（地址 + 账号 + 密码 + 确定），用宿主自己的 Salt UI 组件绘制；点「确定」即校验连接并登录 |
| 自愈 | 宿主「刷新音乐库」会把远程行标成不可读，插件 10 秒内自动恢复；整体重建走 Hook 立即触发 |

配置页「同步」分组可分别关闭正在播放、播放记录、歌单、播放次数导入、封面；「维护」里可以一键撤销写入宿主曲库的全部行。

## 已知缺口

- **服务端删除歌单后，宿主里的副本会保留**（不擅自删用户数据），需要手动删或用「撤销」。
- 官方 Workshop API 目前没有封面扩展点（`library.getCoverById` 只能读内嵌图），所以封面只能走宿主自己的两条原生通道（注册表 + Coil 取流器）。
- **「刷新音乐库」的自愈只能靠轮询**：按钮走的是 suspend 入口（`RepoService.rereadTracks`），
  官方 Hook API 明确不支持挂 suspend 方法（`workshop-hook.md`），所以那条路径由 10 秒定时器兜底；
  只有整体重建 `rebuildMusicLibrary()` 能挂 Hook。

## 实现要点

- **必须走宿主自己的 Room 连接写库**（`RoomDatabase.useConnection`）：宿主的失效追踪靠 TEMP 触发器，
  外部连接写入不会让 UI 的 Flow 重新发射。失败时退到「用宿主 SQLiteDriver 自开连接 + 显式装配追踪」。
- **播放要装拦截器**：桌面构建的播放器拦截器清单里默认没有 `HttpRangeStreamInterceptor`。
  插件用官方方法 Hook 挂在 `PlaybackService.onGetPlayerInitProperties()`（返回的 `PiscesPlayer$Properties`
  里补进拦截器，播放器还没构造，没有「清单被重建清掉」的窗口）与 `onPlayerSet(player)`（兜底），
  启动时对已存在的播放器补一次；Hook 不可用时才退回周期保活。
- **配置页表单用官方 UI Hook**：`afterComposable` 挂在宿主配置页 Composable 的唯一调用点上，
  只在路由的 pluginId 是本插件时绘制整屏表单。调用点不写死混淆名——`HostConfigTarget` 读
  `ComposableSingletons$AppNavigation_desktopKt` 的常量池反推出被混淆的类名/方法名/参数类型。
- **唯一宿主交互线程**：所有碰宿主类的动作都投递到 `spw-nd-host` 串行线程，避免与宿主静态初始化交叉死锁。
- **受控写入**：只碰 `id` 以 `nd-` / `nd-pl-` 开头的行；写前自动备份 `spw.db`(+WAL/SHM) 到插件数据目录 `db-backup/`。
- **封面不注入位图、不改 UI**：播放页封面与歌词走宿主自带的 `CastMediaRegistry`（登记 `coverUrl`/歌词，宿主自己 HTTP 拉）；
  行封面只 Hook 一个公开非 suspend 方法 `DesktopAudioCoverFetcher$Factory.create` 并替换取流器的 `readCover`，
  宿主的解码、缩放、磁盘缓存与负缓存处理全部照常；专辑/艺术家网格用封面桩（宿主只认本地 file URI 的内嵌图）。
- 宿主是 jlink 裁剪运行时：网络只用 `HttpURLConnection`，本地流服务用裸 `ServerSocket`。

## 构建

需要 JDK 25（宿主 API 是 Java 25 字节码）与 Python 3：

```powershell
python tools/build.py                 # 抽取宿主 API → Kotlin(Compose) → javac → 打 .spmod → 自检
python tools/build.py --package-only --classes-dir build/classes
python tools/verify_refs.py           # 静态自检：插件引用的宿主类/方法/字段是否都存在
pwsh -File tools/install.ps1 -Force   # 宿主须已退出
```

`src/main/kotlin` 存在时需要 `tools/.cache/kotlin/` 下的 Kotlin 工具链（Kotlin 2.4.21，与宿主 Kotlin 2.4.x 对齐）：
`kotlin-compiler-embeddable`、`kotlin-stdlib`、`kotlinx-coroutines-core-jvm`、`annotations`、
`kotlin-compose-compiler-plugin-embeddable`；缺失时 `build.py` 会打印下载地址（走本机代理 `127.0.0.1:7897`）。

`tools/verify_refs.py` 是打包前的静态闸门：Compose 编译器插件按它自己那版运行时生成代码，
而运行时用的是宿主打包的那版，生成代码里只要有一个方法在宿主里不存在就会 `NoSuchMethodError`——
这里把插件全部引用的类/方法/字段逐个对宿主 JAR 核对一遍。

宿主内嵌 JAR 默认按 Steam 路径探测，可用 `SPW_HOST_JAR` 指定；JDK 可用 `SPW_JDK_HOME` / `JAVA_HOME` 指定。

## 目录

```
src/main/java/com/nbbnbb/spw/navidrome/
  NavidromePlugin.java      生命周期 + 配置页入口（login / 按钮回调）
  PlaybackExtension.java    官方播放扩展点（零 IO 回调）
  core/                     日志、唯一宿主交互线程、JSON
  host/                     数据库桥（HostDb）、取流拦截器 Hook（HostPlayback）、刷新自愈 Hook（HostRefreshHook）、
                            配置页调用点解析（HostConfigTarget）、曲风归一（HostGenres）、
                            远程媒体注册表（HostCastRegistry）、行封面 Hook（HostCoverHook）
  net/                      Subsonic 客户端、本地回环流服务（/nd/<songId> 音频、/cover/<songId> 封面）
  svc/                      曲库写入、封面（原图缓存 + 封面桩）、歌词、同步编排、DPAPI 凭据、数据模型
src/main/kotlin/com/nbbnbb/spw/navidrome/ui/ConfigPage.kt   配置页表单（Compose + 宿主 Salt UI 组件）
tools/build.py              编译（Kotlin + Java）+ 打包 + 自检
tools/verify_refs.py        插件引用符号的静态自检（依赖 tools/cf.py）
tools/ProbeTarget.java      离线验证配置页 Hook 目标能否解析
tools/install.ps1           安装到宿主插件目录（归档同 ID 旧版本）
tools/SmokeNet.java         协议层冒烟测试（不进插件包）
```

## 第三方组件与来源

### 运行期依赖

- **Salt Player for Windows Workshop API**（`com.xuncorp.spw.workshop.api`）与 **PF4J 3.12.0**（`org.pf4j`）
  由宿主提供，本插件只在编译期以 `compileOnly` 引用，**不随插件包分发**。
- 本插件**零第三方运行期 jar**：只用 JDK 标准库（宿主是 jlink 裁剪运行时，因此网络只用
  `HttpURLConnection`、本地流服务只用裸 `ServerSocket`）。
- Windows 凭据加密复用宿主自带的 JNA（`com.sun.jna.platform.win32.Crypt32Util`，当前用户 DPAPI）。

### 参考与派生实现（均为 MIT）

| 来源 | 许可 | 本插件使用/派生的部分 |
| --- | --- | --- |
| [Mystery00/spw-navidrome-plugin](https://github.com/Mystery00/spw-navidrome-plugin) | MIT | Subsonic 令牌认证与请求封装思路、DPAPI 凭据文件结构、播放有效收听计时规则 |
| [FUFUTPR/spw-netease-plugin](https://github.com/FUFUTPR/spw-netease-plugin) | MIT | 宿主同连接写库（`RoomDatabase.useConnection`）与失效刷新、封面桩（最小 FLAC + PICTURE）、歌单行（`SyncTrack`/`PlaylistTrack`）布局、唯一宿主交互线程纪律 |
| [Moriafly/spw-workshop-api](https://github.com/Moriafly/spw-workshop-api) | Apache-2.0 | 官方插件 API（编译期引用，宿主提供） |

### 数据来源

- 曲目元数据、音频流、封面、歌词、歌单与播放记录均来自**用户自己的 Navidrome 服务器**，
  通过 Subsonic / OpenSubsonic 接口在用户本机读取与回写；本插件不存储、不转发任何内容副本。

## 许可

MIT，见 `LICENSE`。

源码：<https://github.com/syc0000000/spw-navidrome-connector>
