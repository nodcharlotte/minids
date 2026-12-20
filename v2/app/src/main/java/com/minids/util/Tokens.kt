package com.minids.util

import com.minids.data.Msg
import java.util.Locale

/** 粗略 token 估算与摘要计量（手机端界面与网页端共用同一套口径）。 */
object Tokens {

    /** 中文约 0.9 token/字，其它约 0.3 token/字符。 */
    fun estimate(s: String): Int {
        if (s.isEmpty()) return 0
        var cjk = 0
        var other = 0
        for (ch in s) {
            if (ch.code in 0x4E00..0x9FFF || ch.code in 0x3000..0x303F || ch.code in 0xFF00..0xFFEF) {
                cjk++
            } else {
                other++
            }
        }
        return (cjk * 0.9f + other * 0.3f).toInt() + 4
    }

    /** 所有摘要消息（role = system）的 token 估算合计。 */
    fun summary(messages: List<Msg>): Int {
        val list = messages.filter { it.role == "system" }
        if (list.isEmpty()) return 0
        return estimate(list.joinToString("\n") { it.text })
    }

    /** 显示用：12345 -> "12.3k"，10000 -> "10k"，950 -> "950"。 */
    fun short(n: Int): String = when {
        n <= 0 -> "0"
        n < 1000 -> n.toString()
        else -> String.format(Locale.US, "%.1fk", n / 1000.0).let {
            if (it.endsWith(".0k")) it.dropLast(2) + "k" else it
        }
    }
}
