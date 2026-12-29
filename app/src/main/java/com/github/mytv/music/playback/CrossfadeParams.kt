package com.github.mytv.music.playback

/**
 * 每路播放器一份的过渡参数。控制器在淡入淡出时写，音频线程读：
 * 低频交接靠低通 / 高通扫频，尾奏承接靠回声；其余接法两个频率都是 0（不过滤）。
 */
class CrossfadeParams {
    /** 0 表示不启用；单位 Hz。 */
    @Volatile
    var lowPassHz: Float = 0f

    @Volatile
    var highPassHz: Float = 0f

    /** 0..1，混进回声的比例。 */
    @Volatile
    var echoMix: Float = 0f

    fun clear() {
        lowPassHz = 0f
        highPassHz = 0f
        echoMix = 0f
    }
}
