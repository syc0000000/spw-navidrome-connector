# AGENTS.md — SPW Navidrome 曲库连接器

本文件给在本目录工作的 AI Agent 看的：项目是什么、怎么构建验证、哪些约束不能破坏、官方文档在哪。

## 项目是什么

第三方非官方 **Salt Player for Windows（椒盐音乐）** 插件：把 Navidrome 曲库写进宿主原生音乐库，用宿主原生播放器播放，并把正在播放、播放记录、歌单改动同步回 Navidrome。与 Salt Player、Navidrome 均无隶属关系。

- 插件 ID `com.nbbnbb.spw.navidrome`，主类 `NavidromePlugin`，扩展点 `PlaybackExtensionPoint`（`PlaybackExtension`）。
- 申请权限 `class-transform` + `library-read`，提供配置界面（`hasConfig: true`）。
- 宿主 API 是 Java 25 字节码（`targetSpwVersion: 1.20.0`）。
- **元数据唯一事实来源是 `project.json`**：`tools/build.py` 与 `tools/install.ps1` 都只读它。改版本号、类名、扩展点、权限只改这个文件，不要在脚本或源码里另写一份。

## 常用命令

```powershell
python tools/build.py                                   # 抽取宿主 classpath → Kotlin → javac(--release 25) → 打 .spmod → 自检
python tools/build.py --no-clean                        # 保留 build/classes
python tools/build.py --package-only --classes-dir build/classes
python tools/build.py --force-extract                   # 强制重新抽取宿主 classpath
pwsh -File tools/install.ps1 -Force                     # 安装到宿主插件目录（宿主必须完全退出）
pwsh -File tools/install.ps1 -DryRun                    # 只预演，不写盘
```

- 产物：`build/dist/plugin-<pluginId>-<version>.spmod`（就是 ZIP）。
- 环境变量：`SPW_HOST_JAR`（宿主内嵌 JAR，缺省按 Steam 路径探测 `app\ffmpeg-x64.dll`）、`SPW_JDK_HOME` / `JAVA_HOME`（必须是 JDK 25+）。
- `src/main/kotlin` 存在时需要 `tools/.cache/kotlin/` 下的 Kotlin 编译器、stdlib、coroutines、annotations、Compose compiler 插件五个 jar（Kotlin 2.4.21，与宿主 Kotlin 2.4.x 对齐）；缺失时 `build.py` 会报出下载地址（下载走本机代理 `127.0.0.1:7897`）。
- `tools/verify_refs.py` 是打包前的静态闸门：把插件编译产物引用的每个类/方法/字段对宿主 JAR 核对一遍（Compose 编译器插件按它那版运行时生成代码，宿主运行时版本不同就可能 `NoSuchMethodError`）。改 UI/Compose 代码后必须跑一遍。
- `tools/SmokeNet.java` 是协议层冒烟测试（不进插件包），需要 `ND_ADDRESS` / `ND_USER` / `ND_PASS` 环境变量连真实 Navidrome。

## 目录

```
project.json                 插件元数据唯一事实来源
src/main/java/com/nbbnbb/spw/navidrome/
  NavidromePlugin.java       生命周期 + 配置页按钮入口（connectAndSave / syncNow / disconnect / purgeLibrary …）
  PlaybackExtension.java     官方播放扩展点（零 IO 回调）
  core/                      HostWorker（唯一宿主交互线程）、Log、Json
  host/                      HostDb（宿主连接写库）、HostPlayback（取流拦截器装配）、HostGenres、HostCastRegistry、
                             HostCoverHook（行封面 Hook）、HostRefreshHook、HostConfigTarget
  net/                       Subsonic 客户端、StreamServer（/nd/<songId> 音频、/cover/<songId> 封面）
  svc/                       Library（曲库写入）、Sync（同步编排）、Covers、Lyrics、Credentials、Model
src/main/kotlin/…/ui/ConfigPage.kt   Compose 配置页
src/main/resources/preference_config.json
tools/build.py  tools/install.ps1  tools/SmokeNet.java
build/                      构建产物（classes / stage / dist / smoke）
refs3/                      逆向研究资料：宿主 class dump、spw.db 副本、探针脚本、参考插件副本（只在本地）
refs3/workshop-docs/        官方创意工坊文档快照（见下）
```

`build/`、`refs3/`、`tools/.cache/` 都不是源码，不要在里面改实现。`.gitignore` 覆盖 `refs/`、`refs3/`、`build/`、`tools/.cache/`、`*.spmod`、`__pycache__/`、`hs_err_pid*.log`；本目录是 git 仓库（公开仓库 <https://github.com/syc0000000/spw-navidrome-connector>），`refs3/` 不入库。

## 不可破坏的约束

1. **唯一宿主交互线程**：所有触碰宿主类 / 宿主 API 的动作（取数据库实例、写库、装配拦截器、读当前曲目）都投递到 `spw-nd-host` 串行线程（`core/HostWorker`）。原因是宿主启动时会在自己的 Kotlin object 静态初始化里回调插件，插件若同时在别的线程反射读宿主类会交叉等待，表现为「插件跟着播放器一起启动时卡死」。
2. **写库必须走宿主自己的 Room 连接**（`HostDb` → `RoomDatabase.useConnection`）。宿主的失效追踪靠 TEMP 触发器，外部连接写入不会让 UI 的 Flow 重新发射，写进去的行要重启才看得见。退化路径是用宿主 `SQLiteDriver` 自开连接并显式装配失效追踪。
3. **受控写入**：只碰 `id` 以 `nd-` / `nd-pl-` 开头的行（`Library.ID_PREFIX` / `PLAYLIST_PREFIX`），宿主原有行一个字节都不动；拒绝覆盖带宿主云同步/合并状态的行；不写孤儿关联；写前自动备份 `spw.db`(+WAL/SHM) 到插件数据目录 `db-backup/`；`purge` 可一键撤销。封面桩文件统一前缀 `cover-stub-`。
4. **零第三方运行期 jar、不打包宿主类**：宿主 API、PF4J、Kotlin、Compose、JNA 只在编译期引用。`build.py` 自检会拒绝包内出现 `classes/com/xuncorp/` 与 `classes/org/pf4j/`。
5. **宿主是 jlink 裁剪运行时**：网络只用 `HttpURLConnection`，本地流服务只用裸 `ServerSocket`，不要引入外部 HTTP 库或进程。
6. **日志纪律**：宿主回调线程（播放扩展点）上不许调用 `Log`（写盘会拖住播放关键路径），回调里只做内存写和入队。日志写在插件数据目录 `logs/plugin.log`。
7. **封面不注入位图、不改 UI**：播放页封面与歌词走宿主自带的 `CastMediaRegistry`（登记 `coverUrl`/歌词，宿主自己 HTTP 拉）；歌曲列表行封面只 Hook 公开非 suspend 方法 `DesktopAudioCoverFetcher$Factory.create` 并替换取流器的 `readCover`，宿主的解码/缩放/磁盘缓存照常；专辑与艺术家网格用「最小 FLAC + PICTURE」封面桩。
8. **播放需要装配拦截器**：桌面构建的播放器拦截器清单默认没有 `HttpRangeStreamInterceptor`，插件把它补进播放器清单与 `PiscesPlayer$Properties`（有界对象图扫描、幂等，带保活兜底）。`Track.path` 指向本地回环流 `http://127.0.0.1:45330/nd/<songId>`。
9. **凭据只用 Windows 当前用户 DPAPI**（宿主自带 JNA `Crypt32Util`），保存后清空配置里的明文；不要读取真实凭据文件，不要在日志、文档、命令行里出现认证信息，也不要降级成明文保存。
10. **权限被拒要降级而不是崩溃**：`class-transform` / `library-read` 由用户在启用时勾选。官方文档明确：未处理的注册拒绝异常会导致插件启动失败，所以受保护能力必须先 `isPermissionGranted` 或捕获 `PluginPermissionDeniedException`。
11. **生命周期**：插件会被反复启停，每次 `start()` 重新建立注册，`stop()` 释放自己持有的监听器、线程与作用域；不要复用已取消的作用域或已关闭的执行器，不要让旧任务覆盖新状态。快捷键必须在 `start()` 线程内注册；`start()` 与 UI 回调里不许 `join()` / `Future.get()` / `Thread.sleep()` / `runBlocking`。

## 官方创意工坊文档（已拉到 `refs3/workshop-docs/`）

`refs3/workshop-docs/workshop-*.md` 是 2026-12-05 从 <https://saltplayer.com/workshop> 抓取渲染页后转成的 Markdown 快照（非官方源文件），站内互链已改为指向本地文件。写插件相关代码前先查对应文件（下表文件名相对 `refs3/workshop-docs/`）：

| 文件 | 什么时候读 |
| --- | --- |
| `workshop-index.md` | 总览、文档导航、开发者资源入口 |
| `workshop-usage.md` | 安装/本地导入、Steam 订阅、权限勾选、更新与移除 |
| `workshop-getting-started.md` | 主类、扩展点、生命周期、`spmod` 元数据字段 |
| `workshop-configs.md` | `preference_config.json` 结构、`ConfigManager`/`ConfigHelper`、配置监听 |
| `workshop-permissions.md` | 权限枚举、`isPermissionGranted`、拒绝处理、授权生命周期 |
| `workshop-hook.md` | `hookMethod` / `replaceComposable` / `afterComposable` / `appendContent`、线程与参数有效期 |
| `workshop-performance.md` | 启动耗时、后台任务生命周期、高频回调 |
| `workshop-publishing.md` | GitHub 分享与 Steam 创意工坊发布 |

两点注意：

- 官方 `getting-started` 用的是 **Workshop Gradle 插件 + JitPack** 流程；本仓库是自研 `tools/build.py`（要抽取宿主 class、保持零依赖），**不要照官方文档去改构建脚本**。
- 官方 API 目前没有封面扩展点（`library.getCoverById` 只能读内嵌图），所以封面只能走上面第 7 条的宿主原生通道。文档与本仓库实现冲突时以代码为准，改动处要写明原因。

## 验证与交付

- `build.py` 的自检覆盖：manifest 字段与 72 字节折行、`extensions.idx`、`services` 索引、`preference_config.json` 合法性、宿主类未混入、`Plugin-Permissions` 与 `project.json` 一致。自检通过只说明**包结构正确**。
- 涉及宿主反射、Hook、写库、流服务的改动必须在真实宿主里验证：启用插件 → 勾选两项权限 → 配置页「连接并保存」→ 同步曲库 → 播放 / 封面 / 歌词 / 歌单 / 播放记录。**编译通过或自检通过不等于实机可用。**
- 安装会写入用户宿主数据目录并归档旧版本目录，属于对用户环境的改动：先确认宿主已完全退出，必要时先 `-DryRun`。
- 交付时说明实际执行了哪些验证、哪些没能验证；保留用户已有改动，不要顺手扩大改动范围。

## 沟通

中文回复、中文文档与中文代码注释（现状如此）。先给结论，再给验证与限制。
