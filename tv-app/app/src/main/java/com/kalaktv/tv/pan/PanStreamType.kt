package com.kalaktv.tv.pan

/**
 * 直链的媒体类型提示。百度的播放地址路径里没有 .m3u8，播放器按后缀猜不出这是 HLS，
 * 需要调用方把这个值设给 MediaItem 的 mimeType。null 表示让播放器自己判断。
 */
object PanStreamType {
    const val HLS = "application/x-mpegURL"

    fun mimeTypeOf(uri: String): String? =
        if (uri.startsWith("https://pan.baidu.com/api/streaming?") && "type=M3U8" in uri) HLS else null
}
