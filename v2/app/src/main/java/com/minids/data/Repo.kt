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
            chat.copy(messages = chat.messages.map { m ->
                if (m.role == "assistant" && !m.fromGroup &&
                    (m.speaker == "B" || !m.speakerName.isNullOrBlank())
                ) {
                    m.copy(fromGroup = true)
                } else {
                    m
                }
            })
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
