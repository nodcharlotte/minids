package com.minids.data

import kotlinx.serialization.Serializable

@Serializable
data class Attachment(
    val fileId: String,
    val name: String,
    val isImage: Boolean,
    val localPath: String? = null
)

@Serializable
data class Source(
    val title: String,
    val url: String,
    val site: String? = null
)

@Serializable
data class Msg(
    val id: String,
    val role: String,
    val text: String = "",
    val reasoning: String = "",
    val attachments: List<Attachment> = emptyList(),
    val sources: List<Source> = emptyList(),
    val toolCalls: String? = null,
    val searchStatus: String? = null,
    val error: String? = null,
    val thinkingMs: Long = 0L,
    val ts: Long = 0L,
    /** 助手消息的发言者："A" 或 "B"；旧版本没有该字段，一律按 A 处理。 */
    val speaker: String? = null,
    /** 生成这条群聊消息时的角色名快照；单聊消息为 null。 */
    val speakerName: String? = null,
    /** 是否在群聊模式中生成；切换群聊/单聊后仍按消息本身的来源显示名字或摘要标识。 */
    val fromGroup: Boolean = false
)

@Serializable
data class Chat(
    val messages: List<Msg> = emptyList(),
    val updatedAt: Long = 0L
)
