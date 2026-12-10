package com.localinterpreter.tablet.live

/** 长句切分后下一段带了上文音频：把识别结果开头重复上一句的词去掉。 */
internal object TextOverlap {
    private const val MAX_TOKENS = 6

    /**
     * 下一段前面带了上一段结尾的音频，识别结果开头会重复上一句最后几个词（可能只认出半个词，例如 hind/behind）。
     * 把 [cur] 开头和 [prev] 结尾对齐（最多 6 个词/字，长的允许错 1/3，最后一个词必须对上），去掉重叠部分。返回（保留的文字, 去掉的词数）。
     */
    fun strip(prev: String, cur: String): Pair<String, Int> {
        data class Tok(val norm: String, val end: Int)
        fun tokens(s: String): List<Tok> {
            val out = ArrayList<Tok>()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                when {
                    c in '\u3400'..'\u9fff' || c in '\u3040'..'\u30ff' || c in '\uac00'..'\ud7af' -> {
                        out += Tok(c.toString(), i + 1)
                        i++
                    }
                    c.isLetterOrDigit() -> {
                        var j = i
                        while (j < s.length && (s[j].isLetterOrDigit() || s[j] == '\'') &&
                            s[j] !in '\u3400'..'\u9fff'
                        ) j++
                        out += Tok(s.substring(i, j).lowercase(), j)
                        i = j
                    }
                    else -> i++
                }
            }
            return out
        }
        fun similar(a: String, b: String): Boolean =
            a == b || (minOf(a.length, b.length) >= 3 &&
                (a.startsWith(b) || b.startsWith(a) || a.endsWith(b) || b.endsWith(a)))
        val p = tokens(prev).takeLast(MAX_TOKENS)
        val q = tokens(cur)
        if (p.isEmpty() || q.isEmpty()) return cur to 0
        for (k in minOf(p.size, q.size, MAX_TOKENS) downTo 1) {
            var miss = 0
            for (i in 0 until k) if (!similar(p[p.size - k + i].norm, q[i].norm)) miss++
            // 两个词时，上文那个词常被认歪（notice is → The is）：最后一个词完全相同就允许前一个对不上。
            val allowed = if (k == 2 && p.last().norm == q[1].norm && q[1].norm.length >= 2) 1 else k / 3
            if (miss <= allowed && similar(p.last().norm, q[k - 1].norm)) {
                val rest = cur.substring(q[k - 1].end).trimStart { it.isWhitespace() || it in ",.，。、;；:：!！?？" }
                val kept = rest.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                return kept to k
            }
        }
        return cur to 0
    }
}
