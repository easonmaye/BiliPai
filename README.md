# BiliPai「无限试用会员画质」实验补丁（fork 改源码版）

这是把修改版 B 站 APK 里内置的 BiliRoamingX `TrialQualityPatch`（设置项「无限试用会员画质」）搬到 BiliPai 源码里的实验实现。

**它不是 BiliPai 可导入的 BPX 插件**——BiliPai 的插件体系（BPX v2 / JSON 规则 / 内容源插件 / 源码级原生插件 SDK）都没有改播放请求或画质鉴权的钩子，所以只能改源码。功能默认开启，可在设置里自由关闭。

## 原理（与 BiliRoamingX 对应）



| BiliRoamingX                                                                                 | 本补丁                                                                                                                                |
| -------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| `PlayViewUniteReq.vod.is_need_trial = true`                                                  | `PlayViewUniteTrialApi.buildPlayViewUniteTrialRequest` 在 `vod`(field 1) 里写 `is_need_trial`(field 11) = true，`fnval=4048`、`fourk=1` |
| `TrialQualityPatch.makeVipFree`：把 `stream_info.need_vip` 的流改成 `vip_free`，并清掉 `qn_trial_info` | 解析 `PlayViewUniteReply.vod_info.stream_list` 时一律 `needVip = false`；BiliPai 本身不解析 `qn_trial_info`、没有试看倒计时，所以无需清                     |

触发条件（`VideoRepository.fetchTrialVipQualityPlayback`）：

已登录 + 非大会员 + 开关开启 + 没有 AI 原声（`audioLang` 为空）。

任何异常 / 服务端没给目标档位都会**自动回退**到原来的 Web `playurl`（`fetchPlayUrlWithWbiInternal`），关闭开关时完全等于原生逻辑。

## 改了哪些文件



| 文件                                                          | 说明                                                                                          |
| ----------------------------------------------------------- | ------------------------------------------------------------------------------------------- |
| `core-data/.../core/network/grpc/PlayViewUniteTrialApi.kt`  | **新增**。手写 protobuf 编解码（复用 BiliPai 现成的 `ProtoWire` / `BiliGrpcClient`，没有引入 26MB 的 bapis jar） |
| `app/.../core/store/SettingsManager.kt`                     | 新增 `trial_vip_quality` 开关（DataStore + SharedPreferences 同步缓存，默认 `true`）                     |
| `app/.../feature/settings/screen/PlaybackSettingsScreen.kt` | 播放设置 → 「网络与画质」分组里加了一个开关「无限试用会员画质（实验）」                                                       |
| `app/.../data/repository/VideoRepository.kt`                | `fetchWebPlayback` 里优先走试看通道，失败回退 Web                                                        |

`patched-files/` 下是这 4 个文件的完整改后版本；`BiliPai-trial-vip-quality.patch` 是对上游 `main` 的 unified diff。

## 怎么用

### 方式 A：直接覆盖（最省事）



1. fork 或 clone `jay3-yy/BiliPai`（本补丁基于 2026-12 的 main，README 版本号 0.14.6 / 687）。

2. 把 `patched-files/` 下的目录结构整体拷进仓库根目录，覆盖同名文件。

3. 构建。

### 方式 B：打补丁



```
git apply --check BiliPai-trial-vip-quality.patch
git apply BiliPai-trial-vip-quality.patch
```

### 构建



* 本机需要 **JDK 21** + **Android SDK Platform 37.0 和 37.2**（仓库 README 的构建要求）。

* 依赖里有从 GitHub Packages 拉的 Miuix，需要配置 `gpr.user` / `gpr.key`（或 `GITHUB_ACTOR` / `GITHUB_TOKEN`，token 要有 `read:packages`）。

* 产物在 `app/build/outputs/bilipai/dev/`（Debug 不需要 `google-services.json`；Release 需要）。

* 或者直接 push 到自己的 GitHub fork，用仓库自带的 `.github/workflows/Build.yml`（里面有 `packages: read` 权限 + `GITHUB_TOKEN`）出包，省得本地装环境。

* **签名与官方版不同，不能覆盖安装，需要先卸载官方 BiliPai**（或用不同 applicationId 共存）。

> ⚠️ 我这边机器上没有 JDK / Android SDK / Gradle，
>
> **代码没有经过编译验证**
>
> 。如果编译报错，把报错贴给我，我按行改。

## 小号验证步骤



1. 装好自编译 APK，用小号登录（非大会员）。

2. 设置 → 播放设置 → 网络与画质 → 确认「无限试用会员画质（实验）」是开着的（默认开）。

3. 打开一个视频，画质菜单里选 1080P 高码率（112）/ 1080P 60 帧（116）/ 4K（120）。

4. 看日志确认走的是哪条路：



```
adb logcat -s VideoRepo | findstr "Trial playurl"
```



* `Trial playurl ok: qn=112 quality=112 playable=[120, 116, 112, 80, ...]` → gRPC 通了，服务端下发了试看流。

* `Trial playurl empty reply` → gRPC 通了但没解析出流（字段对不上，把 `PlayViewUniteTrialApi` 里的字段号 / 日志发我）。

* `Trial playurl failed, fallback to web: ...` → gRPC 请求本身失败，看后面的异常信息。

## 不生效时优先排查这几处



1. **gRPC 网关**：现在用的是 `BiliGrpcClient` 的默认 `baseUrl = "https://app.bilibili.com"`（BiliPai 其它 gRPC 接口也用它）。如果失败，试 `https://grpc.biliapi.net`：



```
BiliGrpcClient.requestCancellable(
    path = PLAY_VIEW_UNITE_PATH,
    message = request,
    profile = BiliGrpcProfile.ANDROID_SEARCH,
    baseUrl = "https://grpc.biliapi.net",
)
```



1. **客户端版本 profile**：用的是现有的 `ANDROID_SEARCH`（粉版 `android` 8.43.0 /build 8430300）。BiliRoamingX 用的是粉版 7.76.0；如果服务端按版本拒绝，在 `BiliGrpcProfile` 里加一个 `ANDROID_PINK("android", true, 7760700, "7.76.0", ...)` 换掉。

2. **请求字段**：目前只带了 `vod.cid/qn/fnval/fourk/is_need_trial`、`spmid`、`from_spmid`、`bvid`，没带 `extra_content`、`play_ext`、`play_ctrl`。如果返回空 / 业务码报错，按错误码再补（`PlayViewUniteReply` 和各子消息的字段号都来自 BiliRoamingX 仓库里的 `grpc_apis.jar`）。

3. **服务端不给试看**：BiliRoamingX 的说明也写了「只解决试用次数问题，能否试用取决于官方接口，仅支持粉版」。如果日志返回成功但 `playable` 里只有 80/64，说明服务端没给试看流，这个补丁在服务端层面就没法再推了。

4. **试看时长**：如果实际播到几十秒被停，说明服务端在流本身做了截断（不是客户端计时），那种情况本补丁也解决不了。

## 风险提醒



* 违反 B 站用户协议，仅用小号验证，别用主号、别高频请求。

* 服务端接口 / 风控一变就失效，需要自己跟。

* 别把编译好的包公开分发（GPLv3 之外还有平台层面的风险）。