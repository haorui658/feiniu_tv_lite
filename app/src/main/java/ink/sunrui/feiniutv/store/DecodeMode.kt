package ink.sunrui.feiniutv.store

import ink.sunrui.feiniutv.R

/**
 * 播放器视频解码方式：
 * - AUTO：硬解优先，硬解失败时自动回退软解（当前播放会话记住回退）
 * - HARD：强制 MediaCodec 硬解
 * - SOFT：强制 FFmpeg 软解
 */
enum class DecodeMode(val prefValue: String, val labelRes: Int) {
    AUTO("auto", R.string.decode_mode_auto),
    HARD("hard", R.string.decode_mode_hard),
    SOFT("soft", R.string.decode_mode_soft);

    companion object {
        // 默认软解，兼容性最好；需要硬解的用户可在设置中手动切换
        fun fromPref(value: String?): DecodeMode =
            values().firstOrNull { it.prefValue == value } ?: SOFT
    }
}

object DecodeModeStore {
    private const val KEY_DECODE_MODE = "decode_mode"

    fun get(): DecodeMode =
        DecodeMode.fromPref(AppPrefs.get().getString(KEY_DECODE_MODE, null))

    fun set(mode: DecodeMode) {
        AppPrefs.get().edit().putString(KEY_DECODE_MODE, mode.prefValue).apply()
    }
}