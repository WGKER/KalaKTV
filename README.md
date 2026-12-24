# KalaKTV 电视端

运行在安卓电视和盒子上的家用 KTV 应用：遥控器点歌、手机扫码点歌、手机当麦克风、播放本地歌曲，以及百度网盘、夸克网盘和局域网 NAS 里的歌曲。

本项目是 **麦动 Local** 的修改版。

- 原作者：麦动开发者（杨家三郎）
- 原项目：https://github.com/ffeng1386/maidong-ktv-local
- 基线提交：[1716803f](https://github.com/ffeng1386/maidong-ktv-local/tree/1716803f01d0376f56315d250a29364c6e03ca5a)

**免费、开源、禁止任何商业使用。** 完整条款见 [LICENSE](LICENSE)。

## 安装

需要 Android 8.0 及以上的电视或盒子（arm64-v8a 或 armeabi-v7a）。

1. 从 https://github.com/riowang88/KalaKTV/releases 下载电视端 APK。
2. 用 U 盘拷到电视上安装，或用 `adb install`（部分电视禁止 adb 安装）。

应用读写 `MaidongKTV` 存储目录，与麦动原版相同。设备上已经有麦动数据的，请先备份。

手机麦和扫码点歌只应在可信的局域网里使用：麦克风信令没有配对鉴权。

## 从源码构建

需要 JDK 17、Android SDK 37、CMake 3.22.1。

```sh
cd tv-app
./gradlew :maidong:testDebugUnitTest
./gradlew :maidong:assembleDebug
```

SDK 位置用环境变量 `ANDROID_HOME` 指定，或在 `tv-app/local.properties` 写 `sdk.dir=...`。
产物在 `tv-app/maidong/build/outputs/apk/debug/maidong-debug.apk`。

自己构建的包与 Releases 里的包签名不同，两者不能互相覆盖安装。

想让电视提供手机麦安装包下载，构建前按 [tv-app/prebuilt/README.md](tv-app/prebuilt/README.md) 放好 APK。

## 目录

| 路径 | 内容 |
|---|---|
| `tv-app/maidong/` | 电视端模块（基于麦动 Local），说明见其中的 [README](tv-app/maidong/README.md) |
| `tv-app/app/src/main/` | 电视包编译时引用的共用源码：播放、网盘、手机麦、原生音频处理、网页麦页面 |
| `tv-app/app/src/test/` | 手机麦部分的单元测试 |
| `tv-app/prebuilt/` | 放预编译的手机麦安装包 |
| `deploy/` | 可选的 NAS 服务端：Docker 部署文件和步骤 |

## 不在本仓库的部分

这个仓库由作者的私有仓库按文件清单导出，只包含衍生自麦动、以及编译进电视安装包的源码。下面这些是独立编写、不编进电视包源码的部分，没有公开：

- 安卓手机麦克风应用的源码（电视包里内置的是它编译好的 APK）
- 歌曲处理服务端（提供编译好的镜像和部署文件，见 [deploy/](deploy/README.md)）
- 旧版电视应用中没有被引用的代码
- 设计文档、宣传素材、提交历史

因此，模块 README 和代码注释里提到的一些文档和旧代码路径在这里找不到。

## 许可

整个项目按 [麦动原作的非商用协议](LICENSE) 发布。第三方代码和二进制文件各有自己的许可，见 [NOTICE.md](NOTICE.md)。

软件按现状提供，不带任何担保。曲库和网盘内容来自第三方服务或你自己的文件，使用时请遵守当地法律和相应服务的条款。
