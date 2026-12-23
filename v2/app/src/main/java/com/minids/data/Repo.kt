package com.minids.data

import android.content.Context
import kotlinx.serialization.json.Json
import java.io.File

class ChatRepo(ctx: Context) {

    private val file = File(ctx.filesDir, "chat.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun load(): Chat = runCatching {
        if (file.exists()) {
            val chat = json.decodeFromString<Chat>(file.readText())
            // 旧版没有 fromGroup 字段：有名字快照或来自模型B 的助手消息归为群聊消息
            val migrated = chat.copy(messages = chat.messages.map { m ->
                if (m.role == "assistant" && !m.fromGroup &&
                    (m.speaker == "B" || !m.speakerName.isNullOrBlank())
                ) {
                    m.copy(fromGroup = true)
                } else {
                    m
                }
            })
            // 之前版本把每次压缩都存成一条新的 system 摘要，界面上会叠出多个摘要框；
            // 现在统一合并成一条，后一条的文本接在前一条后面，内容不丢。
            val summaries = migrated.messages.filter { it.role == "system" && it.text.isNotBlank() }
            if (summaries.size <= 1) {
                migrated
            } else {
                val first = summaries.first()
                val earlier = summaries.drop(1).map {
                    it.text.trim().removePrefix("【早前对话摘要】").trim()
                }.filter { it.isNotEmpty() }
                val combined = if (earlier.isEmpty()) first.text.trim() else
                    first.text.trim() + "\n\n" + earlier.joinToString("\n\n")
                migrated.copy(
                    messages = listOf(first.copy(text = combined, ts = summaries.last().ts)) +
                        migrated.messages.filter { it.role != "system" }
                )
            }
        } else {
            Chat()
        }
    }.getOrDefault(Chat())

    fun save(chat: Chat) {
        runCatching { file.writeText(json.encodeToString(Chat.serializer(), chat)) }
    }

    fun clear() {
        runCatching { file.delete() }
    }
}
