package io.github.shaonialife.carptocar

/** 两种启动顺序共用 Q4 车机属性。端口、连接 ID 和屏幕 UUID 只取自当前会话。 */
internal object Q4HeadUnit {
    const val MANUFACTURER = "DELPHI"
    const val MODEL = "AUDI 3162"
    const val MAX_FPS = 60
    // P3873 无线主音频和独立导航的时间预缓冲请求，与输出设备延迟分开。
    const val PCM_PREBUFFER_MS = 80L
    val canvas = 1412 to 654
    val display = "${canvas.first}x${canvas.second}"
}
