package ink.sunrui.feiniutv

data class MediaLibrary(
    val guid: String,
    val name: String,
    val itemCount: Int,
    /** 媒体库拼贴封面（来自 mediadb/list 的 posters 字段，已转换为绝对 URL） */
    val posters: List<String> = emptyList()
)
