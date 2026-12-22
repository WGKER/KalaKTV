# 手机麦安装包

电视端可以让安卓手机扫码后直接从电视下载麦克风应用。这个应用的源码不在本仓库，这里只接收编译好的安装包。

1. 从 https://github.com/riowang88/KalaKTV/releases 下载 `kalaktv-mic.apk`。
2. 放到本目录（`tv-app/prebuilt/kalaktv-mic.apk`），再构建电视端。

版本要和 `mic-version.properties` 里的 `versionCode` 一致，构建时会核对包名和版本。
不放这个文件也能构建，只是电视包不带手机麦安装包，手机页面上的“下载安卓麦克风 APK”会下载失败；iPhone 网页麦不受影响。
