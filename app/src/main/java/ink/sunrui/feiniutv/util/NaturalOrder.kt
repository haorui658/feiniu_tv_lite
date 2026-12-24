package ink.sunrui.feiniutv.util

import java.text.Collator
import java.util.Locale

/**
 * 文件名 / 标题自然排序：期望顺序为「0-9 → a-z → 中文（拼音）」。
 *
 * 规则：
 *  1. 连续数字按数值大小比较（"2" < "10"，"01" 与 "1" 视为同值、零填充少的在前）；
 *  2. 非数字片段交给 [Collator]（Locale.CHINA）比较：
 *     - 拉丁字母不区分大小写按 a-z 顺序；
 *     - 中文按拼音顺序；
 *  3. 数字片段永远排在同位置的字母 / 中文之前（即 0-9 排在 a-z 前）；
 *  4. 完全等价（仅大小写/全半角差异）时用原始字符串兜底，保证顺序稳定。
 *
 * API 19 兼容：仅使用 java.text.Collator 与纯 Kotlin 逻辑。
 */
object NaturalOrder {

    private val collator: Collator = Collator.getInstance(Locale.CHINA).apply {
        strength = Collator.PRIMARY
    }

    fun compare(a: String?, b: String?): Int {
        val sa = a?.trim().orEmpty()
        val sb = b?.trim().orEmpty()
        if (sa.isEmpty() && sb.isEmpty()) return 0
        if (sa.isEmpty()) return -1
        if (sb.isEmpty()) return 1

        var i = 0
        var j = 0
        while (i < sa.length && j < sb.length) {
            val ca = sa[i]
            val cb = sb[j]
            if (isAsciiDigit(ca) && isAsciiDigit(cb)) {
                var iEnd = i
                while (iEnd < sa.length && isAsciiDigit(sa[iEnd])) iEnd++
                var jEnd = j
                while (jEnd < sb.length && isAsciiDigit(sb[jEnd])) jEnd++
                // 跳过前导 0 后比较有效位数 → 数值大小
                var iStart = i
                while (iStart < iEnd - 1 && sa[iStart] == '0') iStart++
                var jStart = j
                while (jStart < jEnd - 1 && sb[jStart] == '0') jStart++
                val lenA = iEnd - iStart
                val lenB = jEnd - jStart
                if (lenA != lenB) return if (lenA < lenB) -1 else 1
                for (k in 0 until lenA) {
                    val cha = sa[iStart + k]
                    val chb = sb[jStart + k]
                    if (cha != chb) return if (cha < chb) -1 else 1
                }
                // 数值相同：前导 0 少的排前面
                val zerosA = iStart - i
                val zerosB = jStart - j
                if (zerosA != zerosB) return if (zerosA < zerosB) -1 else 1
                i = iEnd
                j = jEnd
            } else {
                var iEnd = i
                while (iEnd < sa.length && !isAsciiDigit(sa[iEnd])) iEnd++
                var jEnd = j
                while (jEnd < sb.length && !isAsciiDigit(sb[jEnd])) jEnd++
                val chunkA = sa.substring(i, iEnd)
                val chunkB = sb.substring(j, jEnd)
                val c = collator.compare(chunkA, chunkB)
                if (c != 0) return if (c < 0) -1 else 1
                i = iEnd
                j = jEnd
            }
        }
        if (i < sa.length) return 1
        if (j < sb.length) return -1
        return sa.compareTo(sb)
    }

    private fun isAsciiDigit(c: Char): Boolean = c in '0'..'9'

    fun <T> comparator(selector: (T) -> String?): Comparator<T> =
        Comparator { a, b -> compare(selector(a), selector(b)) }
}