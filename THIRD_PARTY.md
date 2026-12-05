# 第三方组件与来源说明

本插件是**第三方非官方插件**，与 Salt Player、Navidrome 均无隶属关系。

## 运行期依赖

- **Salt Player for Windows Workshop API**（`com.xuncorp.spw.workshop.api`）与 **PF4J 3.12.0**（`org.pf4j`）
  由宿主提供，本插件只在编译期以 `compileOnly` 引用，**不随插件包分发**。
- 本插件**零第三方运行期 jar**：只用 JDK 标准库（宿主是 jlink 裁剪运行时，因此网络只用
  `HttpURLConnection`、本地流服务只用裸 `ServerSocket`）。
- Windows 凭据加密复用宿主自带的 JNA（`com.sun.jna.platform.win32.Crypt32Util`，当前用户 DPAPI）。

## 参考与派生实现（均为 MIT）

| 来源 | 许可 | 本插件使用/派生的部分 |
| --- | --- | --- |
| [Mystery00/spw-navidrome-plugin](https://github.com/Mystery00/spw-navidrome-plugin) | MIT | Subsonic 令牌认证与请求封装思路、DPAPI 凭据文件结构、播放有效收听计时规则 |
| [FUFUTPR/spw-netease-plugin](https://github.com/FUFUTPR/spw-netease-plugin) | MIT | 宿主同连接写库（`RoomDatabase.useConnection`）与失效刷新、封面桩（最小 FLAC + PICTURE）、歌单行（`SyncTrack`/`PlaylistTrack`）布局、唯一宿主交互线程纪律 |
| [Moriafly/spw-workshop-api](https://github.com/Moriafly/spw-workshop-api) | Apache-2.0 | 官方插件 API（编译期引用，宿主提供） |

## 数据来源

- 曲目元数据、音频流、封面、歌词、歌单与播放记录均来自**用户自己的 Navidrome 服务器**，
  通过 Subsonic / OpenSubsonic 接口在用户本机读取与回写；本插件不存储、不转发任何内容副本。
