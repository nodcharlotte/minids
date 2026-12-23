package com.minids

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.minids.data.AppSettings
import com.minids.data.Attachment
import com.minids.data.Chat
import com.minids.data.ChatRepo
import com.minids.data.Msg
import com.minids.data.Persona
import com.minids.data.PrefsStore
import com.minids.data.Source
import com.minids.net.ApiException
import com.minids.net.DeepSeekApi
import com.minids.net.Ev
import com.minids.net.WebBridge
import com.minids.net.WebEvents
import com.minids.net.WebFiles
import com.minids.net.WebServer
import com.minids.net.WebAtt
import com.minids.net.WebSink
import com.minids.util.AttachmentUtil
import com.minids.util.GroupChat
import com.minids.util.Lan
import com.minids.util.TextCodec
import com.minids.util.Tokens
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.random.Random

data class UiState(
    val chat: Chat = Chat(),
    val settings: AppSettings = AppSettings(),
    val draft: String = "",
    val pending: List<Attachment> = emptyList(),
    val streaming: Boolean = false,
    val uploading: Boolean = false,
    val compressing: Boolean = false,
    val compressingSummary: Boolean = false,
    val usage: String = "",
    val notice: String? = null,
    val editingId: String? = null,
    val editingText: String = "",
    val editingAttachments: List<Attachment> = emptyList(),
    val balance: String? = null,
    val balanceLoading: Boolean = false,
    val balanceError: String? = null,
    val webOn: Boolean = false,
    val webUrl: String? = null
)

class ChatViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = PrefsStore(app)
    private val repo = ChatRepo(app)
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(UiState(chat = repo.load()))
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val json = Json { encodeDefaults = true }
    private var server: WebServer? = null
    private var localSeq = 0

    private var job: Job? = null
    /** 每次开始新一轮递增；旧的协程收尾时发现序号变了就不碰新状态。 */
    private var turnSeq = 0

    init {
        viewModelScope.launch { prefs.migrateLegacy() }
        viewModelScope.launch {
            prefs.flow.collect { s -> _state.update { it.copy(settings = s) } }
        }
        WebBridge.send = { text, thinking, search, atts, editId, sink ->
            webSend(text, thinking, search, atts, editId, sink)
        }
        WebBridge.upload = { name, mime, bytes -> webUpload(name, mime, bytes) }
        WebBridge.saveLocal = { name, mime, bytes -> webSaveLocal(name, mime, bytes) }
        WebBridge.compress = { runBlocking { runCompress() } }
        WebBridge.snapshot = {
            val st = _state.value
            buildJsonObject {
                put("messages", json.encodeToJsonElement(ListSerializer(Msg.serializer()), st.chat.messages))
                put("usage", st.usage)
                put("model", st.settings.modelName ?: "deepseek-flash")
                put("rounds", st.chat.messages.count { it.role == "user" })
                put("compressing", st.compressing)
                put("groupMode", st.settings.groupMode)
                put("nameA", GroupChat.displayName(st.settings, "A"))
                put("nameB", GroupChat.displayName(st.settings, "B"))
            }.toString()
        }
        WebBridge.imagePath = { id ->
            _state.value.chat.messages
                .flatMap { it.attachments }
                .firstOrNull { it.fileId == id }
                ?.localPath
        }
        WebBridge.getSettings = {
            val s = _state.value.settings
            buildJsonObject {
                put("thinking", s.thinking)
                put("search", s.search)
                put("rev", WebEvents.current())
                put("groupMode", s.groupMode)
                put("nameA", GroupChat.displayName(s, "A"))
                put("nameB", GroupChat.displayName(s, "B"))
            }.toString()
        }
        WebBridge.setSettings = { thinking, search ->
            if (thinking != null) saveThinking(thinking)
            if (search != null) saveSearch(search)
        }
        WebBridge.streaming = { _state.value.streaming }
        WebBridge.stop = { stop() }
    }

    override fun onCleared() {
        stopWeb()
        super.onCleared()
    }

    /* ---------------- 设置 ---------------- */

    fun saveApiKey(v: String) {
        viewModelScope.launch {
            prefs.setApiKey(v)
            // 这里必须用刚保存的 Key，不能读 state：DataStore 的 flow 还没回流
            fetchModelName(v)
        }
    }

    /** 只在“更换但留空关闭”时调用，用当前已保存的 Key 重拉。 */
    fun refreshModelName() {
        fetchModelName(_state.value.settings.apiKey)
    }

    private fun fetchModelName(key: String) {
        if (key.isBlank()) return
        viewModelScope.launch {
            val name = runCatching { DeepSeekApi.modelName(key) }.getOrNull()
            if (!name.isNullOrBlank()) prefs.setModelName(name)
        }
    }

    fun saveContextTokens(v: Int) {
        viewModelScope.launch { prefs.setContextTokens(v) }
    }

    fun saveThinking(v: Boolean) {
        _state.update { it.copy(settings = it.settings.copy(thinking = v)) }
        WebEvents.bump()
        viewModelScope.launch { prefs.setThinking(v) }
    }

    fun saveSearch(v: Boolean) {
        _state.update { it.copy(settings = it.settings.copy(search = v)) }
        WebEvents.bump()
        viewModelScope.launch { prefs.setSearch(v) }
    }

    fun saveDark(v: Boolean) {
        viewModelScope.launch { prefs.setDark(v) }
    }

    /* ---------------- 群聊设置 ---------------- */

    fun saveGroupMode(v: Boolean) {
        if (_state.value.streaming || _state.value.compressing) return
        _state.update { it.copy(settings = it.settings.copy(groupMode = v)) }
        WebEvents.bump()
        viewModelScope.launch { prefs.setGroupMode(v) }
    }

    fun saveGroupKeyA(v: String) {
        _state.update { it.copy(settings = it.settings.copy(groupKeyA = v.trim())) }
        viewModelScope.launch { prefs.setGroupKeyA(v) }
    }

    fun saveGroupKeyB(v: String) {
        _state.update { it.copy(settings = it.settings.copy(groupKeyB = v.trim())) }
        viewModelScope.launch { prefs.setGroupKeyB(v) }
    }

    fun savePersonaA(v: Persona) {
        _state.update { it.copy(settings = it.settings.copy(personaA = v)) }
        WebEvents.bump()
        viewModelScope.launch { prefs.setPersonaA(v) }
    }

    fun savePersonaB(v: Persona) {
        _state.update { it.copy(settings = it.settings.copy(personaB = v)) }
        WebEvents.bump()
        viewModelScope.launch { prefs.setPersonaB(v) }
    }

    fun saveNsfwMode(v: Boolean) {
        if (_state.value.streaming || _state.value.compressing) return
        _state.update { it.copy(settings = it.settings.copy(nsfwMode = v)) }
        viewModelScope.launch { prefs.setNsfwMode(v) }
    }

    /** 群聊「回复轮数」：每个模型每次最多说几条（1–3）。进行中的回合已按开始时的设置运行，不受影响。 */
    fun saveGroupRounds(v: Int) {
        val n = v.coerceIn(1, 3)
        _state.update { it.copy(settings = it.settings.copy(groupRounds = n)) }
        viewModelScope.launch { prefs.setGroupRounds(n) }
    }

    /** 群聊开启时只用群聊的两个 Key；否则用 v1.1 的单聊 Key。 */
    private fun keysReady(s: AppSettings): Boolean =
        if (s.groupMode) s.groupKeyA.isNotBlank() && s.groupKeyB.isNotBlank() else s.apiKey.isNotBlank()

    private fun activeKey(s: AppSettings): String =
        if (s.groupMode) s.groupKeyA.trim().ifBlank { s.groupKeyB.trim() } else s.apiKey.trim()

    private fun missingKeyMessage(s: AppSettings): String =
        if (s.groupMode) "先到群聊设置里填写两个 API Key" else "先到设置里填写 API Key"

    fun loadBalance() {
        val key = activeKey(_state.value.settings)
        if (key.isBlank()) {
            _state.update {
                it.copy(balance = null, balanceError = "未填写 API Key", balanceLoading = false)
            }
            return
        }
        _state.update { it.copy(balanceLoading = true, balanceError = null) }
        viewModelScope.launch {
            try {
                val b = DeepSeekApi.balance(key)
                val symbol = if (b.currency == "USD") "$" else "￥"
                _state.update {
                    it.copy(balance = "$symbol${b.total}", balanceLoading = false, balanceError = null)
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        balanceLoading = false,
                        balanceError = (e as? ApiException)?.message ?: "余额查询失败"
                    )
                }
            }
        }
    }

    /* ---------------- 输入 ---------------- */

    fun setDraft(v: String) {
        val current = _state.value.draft
        // 一次粘贴进来一大段文本，自动转成 txt 附件（与网页端一致）
        if (v.length - current.length > 1500) {
            attachTextAsTxt(v)
            return
        }
        _state.update { it.copy(draft = v) }
    }

    /** 长文本转 txt：上传到 Files API，并留一份本地副本。 */
    fun attachTextAsTxt(text: String) {
        val st = _state.value
        if (!keysReady(st.settings)) {
            _state.update { it.copy(draft = text) }
            notice(missingKeyMessage(st.settings))
            return
        }
        _state.update { it.copy(uploading = true) }
        viewModelScope.launch {
            try {
                val name = "text-${System.currentTimeMillis()}.txt"
                val bytes = text.toByteArray(Charsets.UTF_8)
                val id = DeepSeekApi.uploadBytes(activeKey(st.settings), bytes, name, "text/plain", "user_data")
                val local = saveUpload(bytes, name, "text/plain")
                if (local != null) WebFiles.put(id, local)
                _state.update {
                    it.copy(pending = it.pending + Attachment(id, name, false, local))
                }
            } catch (e: Exception) {
                notice((e as? ApiException)?.message ?: "上传失败：${e.message ?: "未知错误"}")
            } finally {
                _state.update { it.copy(uploading = false) }
            }
        }
    }

    /**
     * 编辑中的 txt 被改写：先落本地，立刻替换附件（保存按钮马上结束）。
     * 真正的上传推迟到发送时，避免保存一次 txt 要等好几秒。
     */
    fun replaceEditAttachment(oldFileId: String, text: String, onDone: (Boolean) -> Unit) {
        val name = "text-${System.currentTimeMillis()}.txt"
        val local = saveUpload(TextCodec.utf8(text), name, "text/plain")
        if (local == null) {
            notice("保存失败")
            onDone(false)
            return
        }
        val token = newLocalToken()
        WebFiles.put(token, local)
        val fresh = Attachment(fileId = token, name = name, isImage = false, localPath = local)
        _state.update { s ->
            s.copy(
                editingAttachments = s.editingAttachments.map {
                    if (it.fileId == oldFileId) fresh else it
                }
            )
        }
        onDone(true)
    }

    private fun newLocalToken(): String = synchronized(this) {
        localSeq++
        "local-${System.currentTimeMillis()}-$localSeq"
    }

    fun removePending(fileId: String) =
        _state.update { s -> s.copy(pending = s.pending.filterNot { it.fileId == fileId }) }

    fun consumeNotice() = _state.update { it.copy(notice = null) }

    private fun notice(msg: String) = _state.update { it.copy(notice = msg) }

    /* ---------------- 附件 ---------------- */

    fun attach(uri: Uri, isImage: Boolean) {
        val st = _state.value
        if (st.uploading) return
        if (!keysReady(st.settings)) {
            notice(missingKeyMessage(st.settings))
            return
        }
        _state.update { it.copy(uploading = true) }
        viewModelScope.launch {
            try {
                val key = activeKey(st.settings)
                val att = if (isImage) {
                    AttachmentUtil.pickImage(getApplication(), uri, key)
                } else {
                    AttachmentUtil.pickFile(getApplication(), uri, key)
                }
                _state.update { it.copy(pending = it.pending + att) }
            } catch (e: Exception) {
                notice((e as? ApiException)?.message ?: "上传失败：${e.message ?: "未知错误"}")
            } finally {
                _state.update { it.copy(uploading = false) }
            }
        }
    }

    /**
     * 多选图片：一次挑多张，顺序上传，一张失败不影响其它。
     * forEdit = true 时加到编辑框的附件里。
     */
    fun attachImages(uris: List<Uri>, forEdit: Boolean = false) {
        if (uris.isEmpty()) return
        val st = _state.value
        if (st.uploading || (st.streaming && forEdit)) return
        if (!keysReady(st.settings)) {
            notice(missingKeyMessage(st.settings))
            return
        }
        val key = activeKey(st.settings)
        _state.update { it.copy(uploading = true) }
        viewModelScope.launch {
            var failed = 0
            var lastError: String? = null
            try {
                for (uri in uris) {
                    try {
                        val att = AttachmentUtil.pickImage(getApplication(), uri, key)
                        _state.update { s ->
                            if (forEdit) {
                                s.copy(editingAttachments = s.editingAttachments + att)
                            } else {
                                s.copy(pending = s.pending + att)
                            }
                        }
                    } catch (e: Exception) {
                        failed++
                        lastError = (e as? ApiException)?.message ?: e.message
                    }
                }
            } finally {
                _state.update { it.copy(uploading = false) }
            }
            if (failed > 0) {
                val tail = lastError ?: "未知错误"
                notice(if (uris.size == 1) "上传失败：$tail" else "$failed 张没能上传：$tail")
            }
        }
    }

    /* ---------------- 发送 ---------------- */

    fun send() {
        val st0 = _state.value
        if (st0.uploading || st0.compressing) return
        if (st0.editingId != null) return
        val text = st0.draft.trim()
        if (text.isEmpty() && st0.pending.isEmpty()) {
            if (st0.streaming) stop()
            return
        }
        if (!keysReady(st0.settings)) {
            notice(missingKeyMessage(st0.settings))
            return
        }
        if (st0.streaming) {
            // 接龙/生成中发出新消息：先截停当前回答，再开始新一轮
            abandonCurrentTurn()
        }
        val st = _state.value

        // 编辑过的 txt 还只是本地文件，发送前补上传
        if (st.pending.any { pendingUpload(it) }) {
            _state.update { it.copy(uploading = true) }
            viewModelScope.launch {
                val result = runCatching { uploadLocals(st.pending) }
                _state.update { s ->
                    s.copy(uploading = false, pending = result.getOrDefault(s.pending))
                }
                result
                    .onSuccess { send() }
                    .onFailure { notice((it as? ApiException)?.message ?: "上传失败：${it.message ?: "未知错误"}") }
            }
            return
        }

        val user = Msg(
            id = uid(),
            role = "user",
            text = text,
            attachments = st.pending,
            ts = now()
        )
        val history = st.chat.messages + user
        _state.update {
            it.copy(
                chat = it.chat.copy(messages = history, updatedAt = now()),
                draft = "",
                pending = emptyList()
            )
        }
        runTurn(history)
    }

    /** 附件是否还没进 DS Files（编辑后只存了本地）。 */
    private fun pendingUpload(a: Attachment): Boolean =
        a.fileId.isBlank() || a.fileId.startsWith("local-")

    private suspend fun uploadLocals(list: List<Attachment>): List<Attachment> {
        if (list.none { pendingUpload(it) }) return list
        val key = activeKey(_state.value.settings)
        if (key.isBlank()) throw ApiException(-1, missingKeyMessage(_state.value.settings))
        return list.map { a ->
            if (!pendingUpload(a)) a else {
                val path = a.localPath ?: throw ApiException(-1, "${a.name} 已丢失，请重新添加")
                val file = File(path)
                if (!file.exists()) throw ApiException(-1, "${a.name} 已丢失，请重新添加")
                val mime = if (a.isImage) "image/jpeg" else "text/plain"
                val id = DeepSeekApi.uploadBytes(key, file.readBytes(), a.name, mime, "user_data")
                WebFiles.put(id, path)
                a.copy(fileId = id)
            }
        }
    }

    fun runTurn(
        history: List<Msg>,
        thinking: Boolean = _state.value.settings.thinking,
        search: Boolean = _state.value.settings.search,
        sink: WebSink? = null
    ) {
        if (_state.value.settings.groupMode) {
            runGroupTurn(history, thinking, search, sink)
        } else {
            runSingleTurn(history, thinking, search, sink)
        }
    }

    /** 单聊（v1.1 模型，即模型A）：无人设，完整记录，B 的发言带标识。 */
    private fun runSingleTurn(
        history: List<Msg>,
        thinking: Boolean,
        search: Boolean,
        sink: WebSink?
    ) {
        val st = _state.value
        val cut = cutHistory(history, st.settings.contextTokens)
        val mapped = GroupChat.buildRequest(cut, "A", st.settings, groupMode = false)
        val trimmed = normalize(mapped)
        val aid = uid()
        val startAt = now()
        val mySeq = ++turnSeq

        _state.update {
            it.copy(
                chat = it.chat.copy(messages = it.chat.messages + Msg(
                    id = aid, role = "assistant", speaker = "A", ts = startAt
                )),
                streaming = true,
                usage = ""
            )
        }

        val text = StringBuilder()
        val think = StringBuilder()

        // 不在主线程收集：手机端一边排版长回复一边收 token 时会把主线程堵住，
        // 网页端的事件也跟着一卡一大段。放到 Default，网页按 token 实时收。
        job = viewModelScope.launch(Dispatchers.Default) {
            try {
                if (mySeq != turnSeq) throw CancellationException()
                sink?.start("A", "", aid)
                DeepSeekApi.chat(st.settings.apiKey, trimmed, thinking, search)
                    .collect { ev ->
                        if (mySeq != turnSeq) throw CancellationException()
                        when (ev) {
                            is Ev.Text -> {
                                text.append(ev.t)
                                patch(aid) { it.copy(text = text.toString(), searchStatus = null) }
                                sink?.text(ev.t)
                            }
                            is Ev.Think -> {
                                think.append(ev.t)
                                patch(aid) { it.copy(reasoning = think.toString()) }
                                sink?.think(ev.t)
                            }
                            is Ev.Status -> {
                                patch(aid) { it.copy(searchStatus = ev.s) }
                                sink?.status(ev.s)
                            }
                            is Ev.Meta -> {
                                patch(aid) { it.copy(toolCalls = ev.toolCalls, sources = ev.sources) }
                                if (ev.sources.isNotEmpty()) {
                                    sink?.sources(json.encodeToString(ListSerializer(Source.serializer()), ev.sources))
                                }
                            }
                            is Ev.Usage -> {
                                val formatted = formatUsage(ev)
                                _state.update { it.copy(usage = formatted) }
                                sink?.usage(formatted)
                            }
                            is Ev.Done -> Unit
                        }
                    }
                patch(aid) {
                    it.copy(
                        thinkingMs = now() - startAt,
                        searchStatus = null
                    )
                }
                sink?.finish(null)
            } catch (e: CancellationException) {
                patch(aid) { it.copy(thinkingMs = now() - startAt, searchStatus = null) }
                sink?.finish("已停止")
            } catch (e: Exception) {
                val msg = (e as? ApiException)?.message ?: e.message ?: "请求失败"
                patch(aid) { it.copy(error = msg, searchStatus = null) }
                sink?.finish(msg)
            } finally {
                if (mySeq == turnSeq) {
                    _state.update { it.copy(streaming = false) }
                    dropEmptyAssistant()
                    persist()
                }
            }
        }
    }

    private data class GroupReply(
        val noReply: Boolean,
        val history: List<Msg>,
        /** 正文末尾带了【无回复】：交给下一位说一轮，然后本轮停止。 */
        val stopAfterNext: Boolean = false
    )

    /** 一个群聊回合里所有请求的用量合计。判断「无回复」的请求同样计费，也算在内。 */
    private class UsageAcc {
        var prompt = 0
        var completion = 0
        var cacheHit = 0

        fun add(u: Ev.Usage) {
            prompt += u.prompt
            completion += u.completion
            cacheHit += u.cacheHit
        }

        fun remove(u: Ev.Usage) {
            prompt -= u.prompt
            completion -= u.completion
            cacheHit -= u.cacheHit
        }
    }

    /** 群聊（两个模型，各自人格）：随机先答，然后另一方自主判断是否接话。 */
    private fun runGroupTurn(
        history: List<Msg>,
        thinking: Boolean,
        search: Boolean,
        sink: WebSink?
    ) {
        val st = _state.value
        val settings = st.settings
        val lastUser = history.lastOrNull { it.role == "user" }
        val mentioned = lastUser?.let { GroupChat.parseMentions(it.text, settings) }.orEmpty()
        val explicit = if (mentioned.isNotEmpty() && mentioned.size < GroupChat.MEMBERS.size) mentioned else emptyList()
        val randomFirst = GroupChat.MEMBERS[Random.nextInt(GroupChat.MEMBERS.size)]
        // 截断起点只在回合开始时定一次，本回合所有请求共用，窗口不在回合中间滑动
        val base = cutHistory(history, settings.contextTokens)
        val mySeq = ++turnSeq
        val usageAcc = UsageAcc()

        _state.update { it.copy(streaming = true, usage = "") }

        job = viewModelScope.launch(Dispatchers.Default) {
            try {
                if (explicit.isNotEmpty()) {
                    // 只让被 @ 的成员按 @ 顺序各回一次，不接龙
                    var current = base
                    var stopAfterNext = false
                    for (sp in explicit) {
                        if (mySeq != turnSeq) throw CancellationException()
                        val res = streamGroupOne(
                            current, sp, settings, thinking, search, sink, mySeq, usageAcc,
                            "用户点名了你，请按你的身份回复一次。"
                        )
                        if (res.noReply) break
                        current = res.history
                        if (stopAfterNext) break
                        if (res.stopAfterNext) stopAfterNext = true
                    }
                } else {
                    // 不 @ 或 @ 全部：随机选一个先答，之后交替，每人最多 groupRounds 条
                    val counts = mutableMapOf("A" to 0, "B" to 0)
                    var speaker = randomFirst
                    var current = base
                    var stopAfterNext = false
                    var first = true
                    val maxSpeak = settings.groupRounds.coerceIn(1, 3)
                    while (counts[speaker]!! < maxSpeak) {
                        if (mySeq != turnSeq) throw CancellationException()
                        val instruction = if (first) {
                            "你是这一轮第一个回复的成员，请按你的身份回答用户的消息。"
                        } else {
                            "现在轮到你接话。如果你有想说的就回复；如果不需要接话，只输出${GroupChat.NO_REPLY}。"
                        }
                        val res = streamGroupOne(
                            current, speaker, settings, thinking, search, sink, mySeq, usageAcc,
                            instruction
                        )
                        if (res.noReply) break
                        current = res.history
                        counts[speaker] = counts[speaker]!! + 1
                        first = false
                        if (stopAfterNext) break
                        if (res.stopAfterNext) stopAfterNext = true
                        speaker = GroupChat.other(speaker)
                    }
                }
                sink?.finish(null)
            } catch (e: CancellationException) {
                sink?.finish("已停止")
            } catch (e: Exception) {
                val msg = (e as? ApiException)?.message ?: e.message ?: "请求失败"
                sink?.finish(msg)
            } finally {
                if (mySeq == turnSeq) {
                    _state.update { it.copy(streaming = false) }
                    dropEmptyAssistant()
                    persist()
                }
            }
        }
    }

    private suspend fun streamGroupOne(
        history: List<Msg>,
        speaker: String,
        settings: AppSettings,
        thinking: Boolean,
        search: Boolean,
        sink: WebSink?,
        mySeq: Int,
        usageAcc: UsageAcc,
        instruction: String
    ): GroupReply {
        if (mySeq != turnSeq) throw CancellationException()
        // history 已在回合开始时按预算截好，这里不再二次截断（再截会让起点在回合中间移动）
        val mapped = GroupChat.buildRequest(history, speaker, settings, groupMode = true, instruction = instruction)
        val trimmed = normalize(mapped)
        val aid = uid()
        val startAt = now()
        val snapName = GroupChat.personaOf(settings, speaker).name.trim().takeIf { it.isNotBlank() }
        val placeholder = Msg(
            id = aid,
            role = "assistant",
            speaker = speaker,
            speakerName = snapName,
            fromGroup = true,
            ts = startAt
        )
        _state.update { it.copy(chat = it.chat.copy(messages = it.chat.messages + placeholder)) }
        sink?.start(speaker, GroupChat.displayName(settings, speaker), aid)

        val key = if (speaker == "B") settings.groupKeyB else settings.groupKeyA
        val raw = StringBuilder()
        val think = StringBuilder()
        var shown = ""
        // 本请求已计入合计的那条用量；同一请求若重复收到用量，先扣掉旧的再加新的，避免重复计算
        var counted: Ev.Usage? = null
        val marker = GroupChat.NO_REPLY

        fun stripMarkers(s: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < s.length) {
                if (s.startsWith(marker, i)) {
                    i += marker.length
                    continue
                }
                sb.append(s[i])
                i++
            }
            return sb.toString()
        }

        // 流式显示：剥掉“无回复”标记；末尾可能是标记开头时先暂存，避免标记闪现
        fun visibleOf(s: String): String {
            var out = stripMarkers(s)
            val maxHold = minOf(out.length, marker.length - 1)
            for (len in maxHold downTo 1) {
                if (out.endsWith(marker.substring(0, len))) {
                    out = out.substring(0, out.length - len)
                    break
                }
            }
            return out
        }

        try {
            DeepSeekApi.chat(key, trimmed, thinking, search).collect { ev ->
                if (mySeq != turnSeq) throw CancellationException()
                when (ev) {
                    is Ev.Text -> {
                        raw.append(ev.t)
                        val vis = visibleOf(raw.toString())
                        if (vis.length > shown.length) {
                            val delta = vis.substring(shown.length)
                            shown = vis
                            patch(aid) { it.copy(text = vis, searchStatus = null) }
                            sink?.text(delta)
                        }
                    }
                    is Ev.Think -> {
                        think.append(ev.t)
                        patch(aid) { it.copy(reasoning = think.toString()) }
                        sink?.think(ev.t)
                    }
                    is Ev.Status -> {
                        patch(aid) { it.copy(searchStatus = ev.s) }
                        sink?.status(ev.s)
                    }
                    is Ev.Meta -> {
                        patch(aid) { it.copy(toolCalls = ev.toolCalls, sources = ev.sources) }
                        if (ev.sources.isNotEmpty()) {
                            sink?.sources(json.encodeToString(ListSerializer(Source.serializer()), ev.sources))
                        }
                    }
                    is Ev.Usage -> {
                        // 群聊显示的是本回合所有请求的合计，而不是最近这一句的
                        counted?.let { usageAcc.remove(it) }
                        usageAcc.add(ev)
                        counted = ev
                        val formatted = formatUsageTotal(usageAcc)
                        _state.update { it.copy(usage = formatted) }
                        sink?.usage(formatted)
                    }
                    is Ev.Done -> Unit
                }
            }
            if (mySeq != turnSeq) throw CancellationException()
            val rawText = raw.toString()
            val finalText = stripMarkers(rawText).trim()
            if (finalText.isEmpty()) {
                removeMessage(aid)
                sink?.drop()
                return GroupReply(true, history)
            }
            // 兜底：模型说了正文却仍在末尾附带【无回复】。正文照常展示，交下一位说一轮后停止。
            val stopAfterNext = rawText.trimEnd().endsWith(marker)
            if (finalText.length > shown.length && finalText.startsWith(shown)) {
                sink?.text(finalText.substring(shown.length))
            }
            patch(aid) { it.copy(text = finalText, thinkingMs = now() - startAt, searchStatus = null) }
            val msg = _state.value.chat.messages.firstOrNull { it.id == aid }
            return GroupReply(false, history + (msg ?: placeholder.copy(text = finalText)), stopAfterNext)
        } catch (e: CancellationException) {
            patch(aid) { it.copy(thinkingMs = now() - startAt, searchStatus = null) }
            throw e
        } catch (e: Exception) {
            val msg = (e as? ApiException)?.message ?: e.message ?: "请求失败"
            patch(aid) { it.copy(error = msg, searchStatus = null) }
            throw e
        }
    }

    private fun removeMessage(id: String) {
        _state.update { s ->
            s.copy(chat = s.chat.copy(messages = s.chat.messages.filterNot { it.id == id }))
        }
    }

    /** 停止当前回答/接龙：取消协程并让旧协程的收尾失效，保留已输出的部分。 */
    private fun abandonCurrentTurn() {
        job?.cancel()
        job = null
        turnSeq++
        _state.update { it.copy(streaming = false) }
        dropEmptyAssistant()
        persist()
    }

    fun stop() {
        abandonCurrentTurn()
    }

    /* ---------------- 电脑访问 ---------------- */

    fun setWeb(enabled: Boolean) {
        if (!enabled) {
            stopWeb()
            return
        }
        if (!keysReady(_state.value.settings)) {
            notice(missingKeyMessage(_state.value.settings))
            return
        }
        if (server != null) return
        val s = WebServer(getApplication<Application>().assets, 8080)
        try {
            s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        } catch (e: Exception) {
            runCatching { s.stop() }
            _state.update { st -> st.copy(webOn = false, webUrl = null) }
            notice("启动失败：${e.message ?: "端口 8080 可能被占用"}")
            return
        }
        server = s
        val ip = Lan.ipv4() ?: "127.0.0.1"
        _state.update { it.copy(webOn = true, webUrl = "http://$ip:8080") }
    }

    private fun stopWeb() {
        runCatching { server?.stop() }
        server = null
        _state.update { it.copy(webOn = false, webUrl = null) }
    }

    private fun webSend(
        text: String,
        thinking: Boolean,
        search: Boolean,
        atts: List<WebAtt>,
        editId: String?,
        sink: WebSink
    ) {
        val st = _state.value
        if (!keysReady(st.settings)) {
            sink.finish(missingKeyMessage(st.settings))
            return
        }
        if (st.compressing) {
            sink.finish("正在压缩中，请稍候")
            return
        }
        val attachments = runBlocking(Dispatchers.IO) {
            runCatching {
                atts.map {
                    val id = if (it.fileId.isBlank() || it.fileId.startsWith("local-")) {
                        val path = WebFiles.get(it.fileId)
                            ?: throw ApiException(-1, "${it.name} 已丢失，请重新上传")
                        val mime = if (it.isImage) "image/jpeg" else "text/plain"
                        DeepSeekApi.uploadBytes(activeKey(st.settings), File(path).readBytes(), it.name, mime, "user_data")
                            .also { real -> WebFiles.put(real, path) }
                    } else {
                        it.fileId
                    }
                    Attachment(
                        fileId = id,
                        name = it.name,
                        isImage = it.isImage,
                        localPath = it.localPath
                    )
                }
            }
        }.getOrElse {
            sink.finish((it as? ApiException)?.message ?: "上传失败：${it.message ?: "未知错误"}")
            return
        }

        val history = if (editId != null) {
            val index = st.chat.messages.indexOfFirst { it.id == editId }
            if (index < 0) {
                sink.finish("这条消息已经不在了")
                return
            }
            val original = st.chat.messages[index]
            st.chat.messages.take(index) + original.copy(text = text, attachments = attachments)
        } else {
            st.chat.messages + Msg(
                id = uid(),
                role = "user",
                text = text,
                attachments = attachments,
                ts = now()
            )
        }

        _state.update {
            it.copy(chat = it.chat.copy(messages = history, updatedAt = now()))
        }
        if (editId != null) cleanupImages()
        runTurn(history, thinking, search, sink)
    }

    private fun webUpload(name: String, mime: String, bytes: ByteArray): String {
        val key = activeKey(_state.value.settings)
        if (key.isBlank()) return """{"error":"未填写 API Key"}"""
        return runBlocking(Dispatchers.IO) {
            runCatching {
                val isImage = mime.startsWith("image/")
                // 记事本存的 GBK/ANSI 文本先转成 UTF-8，模型读到的才不是乱码
                val body = if (TextCodec.isText(mime, name)) TextCodec.utf8(TextCodec.decode(bytes)) else bytes
                val lower = name.lowercase()
                val needsParse = listOf(".pdf", ".doc", ".docx", ".ppt", ".pptx").any { lower.endsWith(it) }
                val purpose = if (needsParse) "text_recognition" else "user_data"
                val id = DeepSeekApi.uploadBytes(key, body, name, mime, purpose)
                val local = saveUpload(body, name, mime)
                if (local != null) WebFiles.put(id, local)
                buildJsonObject {
                    put("fileId", id)
                    put("name", name)
                    put("isImage", isImage)
                    if (local != null) put("localPath", local)
                }.toString()
            }.getOrElse {
                """{"error":"${(it.message ?: "上传失败").replace("\"", "'")}"}"""
            }
        }
    }

    /** 只写本地，返回一个 local- 令牌；发送时再传给 DS。 */
    private fun webSaveLocal(name: String, mime: String, bytes: ByteArray): String {
        val body = if (TextCodec.isText(mime, name)) TextCodec.utf8(TextCodec.decode(bytes)) else bytes
        val local = saveUpload(body, name, mime) ?: return """{"error":"保存失败"}"""
        val token = newLocalToken()
        WebFiles.put(token, local)
        return buildJsonObject {
            put("fileId", token)
            put("name", name)
            put("isImage", mime.startsWith("image/"))
            put("localPath", local)
        }.toString()
    }

    /* ---------------- 编辑重发 ---------------- */

    fun startEdit(id: String) {
        val st = _state.value
        if (st.streaming || st.uploading || st.compressing) return
        val m = st.chat.messages.firstOrNull { it.id == id } ?: return
        if (m.role != "user") return
        _state.update {
            it.copy(editingId = id, editingText = m.text, editingAttachments = m.attachments)
        }
    }

    fun setEditText(v: String) = _state.update { it.copy(editingText = v) }

    fun cancelEdit() = _state.update {
        it.copy(editingId = null, editingText = "", editingAttachments = emptyList())
    }

    /** 直接编辑摘要正文；只改这条摘要，不触发新回答。 */
    fun saveSummary(id: String, text: String): Boolean {
        val st = _state.value
        if (st.streaming || st.compressing) return false
        val body = text.trim()
        if (body.isEmpty()) {
            notice("摘要不能为空")
            return false
        }
        if (st.chat.messages.none { it.id == id && it.role == "system" }) return false
        _state.update { s ->
            s.copy(
                chat = s.chat.copy(
                    messages = s.chat.messages.map {
                        if (it.id == id) it.copy(text = body) else it
                    },
                    updatedAt = now()
                )
            )
        }
        persist()
        return true
    }

    fun removeEditAttachment(fileId: String) = _state.update { s ->
        s.copy(editingAttachments = s.editingAttachments.filterNot { it.fileId == fileId })
    }

    fun attachToEdit(uri: Uri) {
        val st = _state.value
        if (st.uploading) return
        if (!keysReady(st.settings)) {
            notice(missingKeyMessage(st.settings))
            return
        }
        _state.update { it.copy(uploading = true) }
        viewModelScope.launch {
            try {
                val a = AttachmentUtil.pickImage(getApplication(), uri, activeKey(st.settings))
                _state.update { it.copy(editingAttachments = it.editingAttachments + a) }
            } catch (e: Exception) {
                notice((e as? ApiException)?.message ?: "上传失败：${e.message ?: "未知错误"}")
            } finally {
                _state.update { it.copy(uploading = false) }
            }
        }
    }

    fun submitEdit() {
        val st = _state.value
        if (st.streaming) return
        val id = st.editingId ?: return
        val text = st.editingText.trim()
        if (text.isEmpty() && st.editingAttachments.isEmpty()) {
            notice("内容不能为空")
            return
        }
        val index = st.chat.messages.indexOfFirst { it.id == id }
        if (index < 0) return

        if (st.editingAttachments.any { pendingUpload(it) }) {
            _state.update { it.copy(uploading = true) }
            viewModelScope.launch {
                val result = runCatching { uploadLocals(st.editingAttachments) }
                _state.update { s ->
                    s.copy(uploading = false, editingAttachments = result.getOrDefault(s.editingAttachments))
                }
                result
                    .onSuccess { submitEdit() }
                    .onFailure { notice((it as? ApiException)?.message ?: "上传失败：${it.message ?: "未知错误"}") }
            }
            return
        }

        val edited = st.chat.messages[index].copy(text = text, attachments = st.editingAttachments)
        val truncated = st.chat.messages.take(index) + edited

        _state.update {
            it.copy(
                chat = it.chat.copy(messages = truncated, updatedAt = now()),
                editingId = null,
                editingText = "",
                editingAttachments = emptyList()
            )
        }
        runTurn(truncated)
        cleanupImages()
    }

    /* ---------------- 新建 / 压缩 ---------------- */

    fun newChat() {
        if (_state.value.streaming) return
        job?.cancel()
        job = null
        _state.update {
            it.copy(
                chat = Chat(),
                draft = "",
                pending = emptyList(),
                usage = "",
                notice = null,
                streaming = false,
                editingId = null,
                editingText = "",
                editingAttachments = emptyList()
            )
        }
        repo.clear()
        cleanupImages()
    }

    fun compress() {
        if (_state.value.streaming || _state.value.compressing) return
        viewModelScope.launch { runCompress() }
    }

    fun compressSummary() {
        if (_state.value.streaming || _state.value.compressing) return
        viewModelScope.launch { runCompressSummary() }
    }

    private suspend fun runCompress(): Boolean {
        val st = _state.value
        if (st.streaming || st.compressing) return false
        if (!keysReady(st.settings)) {
            notice(missingKeyMessage(st.settings))
            return false
        }

        val msgs = st.chat.messages
        val oldSummaries = msgs.filter { it.role == "system" }
        val userIdx = msgs.withIndex().filter { it.value.role == "user" }.map { it.index }
        val rounds = userIdx.size

        // 超过 10 轮：只压最近 10 轮之前的；10 轮以内：全压，一条不留
        val head: List<Msg>
        val tail: List<Msg>
        if (rounds > KEEP_ROUNDS) {
            val cut = userIdx[rounds - KEEP_ROUNDS]
            head = msgs.subList(0, cut)
            tail = msgs.subList(cut, msgs.size)
        } else {
            head = msgs
            tail = emptyList()
        }

        if (head.none { it.role == "user" || it.role == "assistant" }) {
            notice("没有可压缩的会话")
            return false
        }

        _state.update { it.copy(compressing = true) }
        return try {
            // 压缩会话每次只压缩本次范围内的旧消息，生成一份新的普通摘要；
            // 已有摘要文本保留，新摘要直接追加在它后面，仍然只有一条摘要消息。
            // 群聊里仍用模型A（角色名）/模型B（角色名）区分发言者。
            val dfDay = java.text.SimpleDateFormat("M月d日", Locale.CHINA)
            val dfTime = java.text.SimpleDateFormat("HH:mm", Locale.CHINA)
            val prompt = buildString {
                append("下面是一段对话记录（按日期分节）。请把它压缩成一份摘要：按日期分节整理，日期从早到晚；")
                append("每天写成一大段（同一天的用户和模型发言合并在同一段，不要拆成多条列表），")
                append("段首写明日期（如「12月23日：」）；保留关键事实、结论、决定、用户偏好、重要细节。")
                append("用中文，最多 2000 字，只输出摘要正文，不要开场白。\n\n")
                append("摘要里凡是概括对话内容，都必须标明说话人物，写作「用户：…」「模型A：…」，")
                append("群聊里的助手写作「模型A（角色名）：…」「模型B（角色名）：…」。\n\n")
                append("记录的节标题是日期，方括号里是时间。\n\n")
                var currentDay = ""
                head.forEach { m ->
                    if (m.role == "system") return@forEach
                    if (m.text.isBlank() && m.attachments.isEmpty()) return@forEach
                    val who = when (m.role) {
                        "user" -> "用户"
                        "assistant" -> GroupChat.fullLabelOf(m)
                        else -> "备注"
                    }
                    val day = if (m.ts > 0) dfDay.format(java.util.Date(m.ts)) else "未标日期"
                    if (day != currentDay) {
                        append("=== ").append(day).append(" ===\n")
                        currentDay = day
                    }
                    val stamp = if (m.ts > 0) "[" + dfTime.format(java.util.Date(m.ts)) + "] " else ""
                    if (m.text.isNotBlank()) {
                        append(stamp).append(who).append("：").append(m.text).append("\n\n")
                    } else {
                        append(stamp)
                    }
                    if (m.attachments.isNotEmpty()) {
                        append("（附件：").append(m.attachments.joinToString("、") { it.name }).append("）\n\n")
                    }
                }
            }
            val sb = StringBuilder()
            var streamDone = false
            DeepSeekApi.chat(
                key = activeKey(st.settings),
                messages = listOf(Msg(id = uid(), role = "user", text = prompt)),
                thinking = false,
                search = false
            ).collect {
                when (it) {
                    is Ev.Text -> sb.append(it.t)
                    is Ev.Done -> streamDone = true
                    else -> Unit
                }
            }

            val body = sb.toString().trim()
            if (body.isEmpty()) throw IllegalStateException("模型没有返回摘要")
            if (!streamDone) throw IllegalStateException("摘要响应不完整，未替换原会话")

            val previousTexts = oldSummaries.map { it.text.trim() }.filter { it.isNotEmpty() }
            val previous = when {
                previousTexts.isEmpty() -> ""
                previousTexts.size == 1 -> previousTexts[0]
                else -> previousTexts[0] + "\n\n" +
                    previousTexts.drop(1).joinToString("\n\n") {
                        it.removePrefix("【早前对话摘要】").trim()
                    }
            }
            val summaryText = if (previous.isEmpty()) "【早前对话摘要】\n$body" else "$previous\n\n$body"
            val summary = Msg(
                id = oldSummaries.firstOrNull { it.text.isNotBlank() }?.id ?: uid(),
                role = "system",
                text = summaryText,
                ts = now()
            )
            _state.update {
                it.copy(chat = Chat(messages = listOf(summary) + tail, updatedAt = now()))
            }
            persist()
            cleanupImages()
            val kept = tail.count { it.role == "user" }
            notice(if (kept == 0) "已全部压缩成摘要" else "已压缩，保留最近 $kept 轮")
            true
        } catch (e: Exception) {
            notice((e as? ApiException)?.message ?: "压缩失败：${e.message ?: "未知错误"}")
            false
        } finally {
            _state.update { it.copy(compressing = false) }
        }
    }

    /** 压缩摘要：主要压“历史对话时间线”，其余三段基本保留，规则严格要求原样保留。 */
    private suspend fun runCompressSummary(): Boolean {
        val st = _state.value
        if (st.streaming || st.compressing) return false
        if (!keysReady(st.settings)) {
            notice(missingKeyMessage(st.settings))
            return false
        }
        val summaries = st.chat.messages.filter { it.role == "system" }
        if (summaries.isEmpty()) {
            notice("还没有摘要可压缩")
            return false
        }
        val current = Tokens.summary(st.chat.messages)
        if (current <= SUMMARY_KEEP_TOKENS) {
            notice("摘要约 ${Tokens.short(current)} token，未超过 ${Tokens.short(SUMMARY_KEEP_TOKENS)}，无需压缩")
            return false
        }

        _state.update { it.copy(compressing = true, compressingSummary = true) }
        return try {
            val raw = summaries.joinToString("\n\n") { it.text.trim() }
            val prompt = buildString {
                append("下面是一份已有的对话摘要（可能由多份摘要累积而成），请把它重新整理压缩成一份摘要，")
                append("严格使用以下三段结构：\n\n")
                append("【会话规则与要求】\n用户提出的规则、约束、要求与用户偏好，严格保留，不得删改要点。\n\n")
                append("【用户基础信息】\n基本保留，只在明显重复时精简。\n\n")
                append("【历史对话时间线】\n这是主要压缩对象：合并重复内容、删去次要细节，按日期保留关键事件，")
                append("并保留准确的发言者标识（用户 / 模型A / 模型A（名称） / 模型B（名称））。\n\n")
                append("总长度不超过 ${Tokens.short(SUMMARY_KEEP_TOKENS)} token")
                append("（约 ${(SUMMARY_KEEP_TOKENS * 1.1).toInt()} 个汉字）。只输出摘要正文，不要开场白。\n\n")
                append("凡是概括历史对话内容，都必须标明说话人物，写作「用户：…」「模型A：…」，")
                append("群聊里的助手写作「模型A（角色名）：…」「模型B（角色名）：…」。\n\n")
                append("三段必须全部输出，标题不能省略；【历史对话时间线】不能为空。\n\n")
                append(raw)
            }
            val sb = StringBuilder()
            var streamDone = false
            DeepSeekApi.chat(
                key = activeKey(st.settings),
                messages = listOf(Msg(id = uid(), role = "user", text = prompt)),
                thinking = false,
                search = false,
                maxTokens = SUMMARY_KEEP_TOKENS + 2048
            ).collect {
                when (it) {
                    is Ev.Text -> sb.append(it.t)
                    is Ev.Done -> streamDone = true
                    else -> Unit
                }
            }

            val body = sb.toString().trim()
            if (body.isEmpty()) throw IllegalStateException("模型没有返回摘要")
            if (!streamDone) throw IllegalStateException("摘要响应不完整，未替换原会话")
            ensureSummaryComplete(body)

            val summary = Msg(
                id = uid(),
                role = "system",
                text = "【早前对话摘要】\n$body",
                ts = now()
            )
            val others = st.chat.messages.filter { it.role != "system" }
            _state.update {
                it.copy(chat = Chat(messages = listOf(summary) + others, updatedAt = now()))
            }
            persist()
            cleanupImages()
            notice("摘要已压缩到约 ${Tokens.short(Tokens.estimate(summary.text))} token")
            true
        } catch (e: Exception) {
            notice((e as? ApiException)?.message ?: "压缩失败：${e.message ?: "未知错误"}")
            false
        } finally {
            _state.update { it.copy(compressing = false, compressingSummary = false) }
        }
    }

    /* ---------------- 内部工具 ---------------- */

    private fun patch(id: String, block: (Msg) -> Msg) {
        _state.update { s ->
            s.copy(chat = s.chat.copy(messages = s.chat.messages.map { if (it.id == id) block(it) else it }))
        }
    }

    private fun dropEmptyAssistant() {
        _state.update { s ->
            val list = s.chat.messages
            val last = list.lastOrNull()
            if (last != null && last.role == "assistant" && last.text.isEmpty() &&
                last.reasoning.isEmpty() && last.error == null
            ) {
                s.copy(chat = s.chat.copy(messages = list.dropLast(1)))
            } else {
                s
            }
        }
    }

    private fun persist() {
        val chat = _state.value.chat
        io.launch { repo.save(chat) }
    }

    /** 网页上传的文件在手机留一份：图片可直接显示，文本可在网页里再次编辑。 */
    private fun saveUpload(bytes: ByteArray, name: String, mime: String): String? = runCatching {
        val ext = when {
            name.contains('.') -> name.substringAfterLast('.').lowercase().take(8)
            mime.contains("png", true) -> "png"
            mime.contains("jpeg", true) -> "jpg"
            mime.contains("webp", true) -> "webp"
            mime.contains("gif", true) -> "gif"
            mime.startsWith("text/") -> "txt"
            else -> "bin"
        }
        val dir = File(getApplication<Application>().filesDir, "uploads").apply { mkdirs() }
        val file = File(dir, "u_${System.currentTimeMillis()}.$ext")
        file.writeBytes(bytes)
        file.absolutePath
    }.getOrNull()

    /** 删除不再被任何消息引用的图片/附件，避免历史/压缩后留下垃圾。 */
    private fun cleanupImages() {
        val keep = (
            _state.value.chat.messages.flatMap { it.attachments } +
                _state.value.editingAttachments +
                _state.value.pending
            )
            .mapNotNull { it.localPath }
            .toSet()
        runCatching {
            val base = getApplication<Application>().filesDir
            listOf(File(base, "images"), File(base, "uploads")).forEach { dir ->
                dir.listFiles()?.forEach { f -> if (f.absolutePath !in keep) f.delete() }
            }
        }
    }

    /** 上下文截断的起点（消息 id）。同一个起点会沿用很多回合，避免窗口每回合往后滑、让前缀缓存整段失效。 */
    private var cutAnchorId: String? = null

    /**
     * 按预算决定本回合发给模型的历史，回合开始时只算一次，回合内的所有请求共用同一个起点：
     * - 上次的起点还在、且从它到末尾没超预算：沿用，前缀不变，缓存可命中；
     * - 超预算：一次性裁到预算的 70%，起点对齐到 user 消息（避免请求以 assistant 开头，API 会 400），
     *   之后好几个回合都不用再动；
     * - 摘要（system）始终保留。
     * 回合内新增的消息允许略微超出预算，预算本来就是本地估算。
     */
    private fun cutHistory(history: List<Msg>, budget: Int): List<Msg> {
        if (budget <= 0) return history
        val systems = history.filter { it.role == "system" }
        val body = history.filter { it.role != "system" }
        if (body.isEmpty()) return history

        fun costFrom(i: Int): Int {
            var t = 0
            for (k in i until body.size) t += cost(body[k])
            return t
        }

        var start = cutAnchorId?.let { id -> body.indexOfFirst { it.id == id } } ?: -1
        if (start < 0) start = 0
        if (costFrom(start) > budget) {
            val target = (budget * 0.7f).toInt()
            var total = 0
            var s = body.size
            for (i in body.indices.reversed()) {
                val c = cost(body[i])
                if (total + c > target && s < body.size) break
                total += c
                s = i
            }
            while (s < body.size && body[s].role != "user") s++
            start = if (s < body.size) s else body.indexOfLast { it.role == "user" }.coerceAtLeast(0)
        }
        cutAnchorId = body[start].id
        return systems + body.drop(start)
    }

    /** 去掉失败的空气泡，合并相邻 user 消息，保持 user/assistant 交替。 */
    private fun normalize(messages: List<Msg>): List<Msg> {
        val out = mutableListOf<Msg>()
        for (m in messages) {
            if (m.role == "assistant" && m.text.isBlank() && m.toolCalls.isNullOrBlank()) continue
            val last = out.lastOrNull()
            if (m.role == "user" && last != null && last.role == "user") {
                out[out.size - 1] = last.copy(
                    text = listOf(last.text, m.text).filter { it.isNotBlank() }.joinToString("\n\n"),
                    attachments = last.attachments + m.attachments
                )
            } else {
                out += m
            }
        }
        return out
    }

    private fun cost(m: Msg): Int {
        var c = estimate(m.text)
        m.attachments.forEach { a ->
            c += if (a.isImage) 1024 else 3000
        }
        m.sources.forEach { c += 80 }
        return c
    }

    private fun estimate(s: String): Int = Tokens.estimate(s)

    /** 压缩摘要结果必须三段齐全且都有内容，否则不能覆盖之前的摘要。 */
    private fun ensureSummaryComplete(body: String) {
        val required = listOf("【会话规则与要求】", "【用户基础信息】", "【历史对话时间线】")
        val missing = required.filter { !body.contains(it) }
        if (missing.isNotEmpty()) {
            throw IllegalStateException("摘要不完整，缺少${missing.joinToString("、")}，未替换原会话")
        }
        val positions = required.map { it to body.indexOf(it) }.sortedBy { it.second }
        positions.forEachIndexed { i, (head, pos) ->
            val end = if (i + 1 < positions.size) positions[i + 1].second else body.length
            if (body.substring(pos + head.length, end).trim().isBlank()) {
                throw IllegalStateException("摘要的${head}内容为空，未替换原会话")
            }
        }
    }

    private fun formatUsage(u: Ev.Usage): String {
        val pct = if (u.prompt > 0) Math.round(u.cacheHit * 100f / u.prompt) else 0
        return "输入 ${compact(u.prompt)} token · 缓存命中 $pct% · 输出 ${compact(u.completion)} token"
    }

    /** 群聊回合合计：不再统计请求次数，命中率按合计的输入 token 算。 */
    private fun formatUsageTotal(a: UsageAcc): String {
        val pct = if (a.prompt > 0) Math.round(a.cacheHit * 100f / a.prompt) else 0
        return "本轮，输入 ${compact(a.prompt)} token · 缓存命中 $pct% · 输出 ${compact(a.completion)} token"
    }

    private fun compact(v: Int): String =
        if (v >= 1000) String.format(Locale.US, "%.1fk", v / 1000f) else v.toString()

    private fun uid() = UUID.randomUUID().toString().take(8)

    private fun now() = System.currentTimeMillis()

    companion object {
        const val KEEP_ROUNDS = 10

        /** 压缩摘要的目标（约 10k token）。 */
        const val SUMMARY_KEEP_TOKENS = 10_000
    }
}
