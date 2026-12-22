# 来源与第三方组件

## 麦动 Local

- 原作者：麦动开发者（杨家三郎），版权所有 (c) 2026
- 原项目：https://github.com/ffeng1386/maidong-ktv-local（提交 1716803f）
- 许可：非商用协议，全文见 [LICENSE](LICENSE)

`tv-app/maidong/` 在其基础上修改。

## 随源码分发的第三方代码

| 组件 | 位置 | 许可 |
|---|---|---|
| [CherryAVP](https://github.com/cherry-embedded/CherryAVP) 啸叫抑制（有修改） | `tv-app/app/src/main/cpp/cherryavp/` | Apache-2.0，见 `tv-app/app/src/main/assets/licenses/cherryavp.txt`、`apache-2.0.txt` |
| [PL_MPEG](https://github.com/phoboslab/pl_mpeg) MP2 解码（移植为 Kotlin） | `tv-app/app/src/main/java/com/kalaktv/tv/audio/mp2/` | MIT，见 `tv-app/app/src/main/assets/licenses/mit-pl_mpeg.txt` |
| [OpenCC](https://github.com/BYVoid/OpenCC) 繁简单字表（精简） | `tv-app/maidong/src/main/assets/zh_tw2s.txt` | Apache-2.0 |

## 随源码分发的二进制文件

以下文件与麦动 Local 原项目中的文件逐字节相同。

| 文件 | 说明 |
|---|---|
| `tv-app/maidong/libs/original-ijk-runtime.jar`、`jniLibs/*/libijkplayer.so`、`libijksdl.so` | [ijkplayer](https://github.com/bilibili/ijkplayer)，上游项目以 LGPL-2.1 或更新版本发布 |
| `jniLibs/*/libijkffmpeg.so` | [FFmpeg](https://ffmpeg.org)（ff4.0--ijk0.8.8），库内标注 LGPL-2.1 或更新版本，构建参数含 `--disable-gpl` |
| `jniLibs/armeabi-v7a/libc++_shared.so` | Android NDK 的 LLVM libc++，Apache-2.0 WITH LLVM-exception |
| `tv-app/gradle/wrapper/gradle-wrapper.jar` | Gradle Wrapper，Apache-2.0 |

LGPL-2.1 全文见 [licenses/LGPL-2.1.txt](licenses/LGPL-2.1.txt)。这些库是独立的动态库，可以用自己编译的同名文件替换后重新打包。

对应源码：ijkplayer 见 https://github.com/bilibili/ijkplayer （k0.8.8），FFmpeg 见 https://github.com/bilibili/FFmpeg （ff4.0--ijk0.8.8）。二进制由上游项目提供，本仓库没有改动，也没有核对过它们与上述源码逐一对应。

## 构建时从 Maven 下载的依赖

AndroidX、Media3、OkHttp、okdownload、ZXing、TinyPinyin、WebRTC 预编译包等，各自的许可随其发布包。
