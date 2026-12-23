package com.minids.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.minids.util.KeyCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private val Context.store by preferencesDataStore("settings")

data class Persona(
    val name: String = "",
    val callUser: String = "",
    val desc: String = ""
)

data class AppSettings(
    val apiKey: String = "",
    val contextTokens: Int = 131072,
    val thinking: Boolean = false,
    val search: Boolean = false,
    val dark: Boolean = false,
    val modelName: String? = null,
    /** 群聊模式：开启后只用群聊里的两个 Key，v1.1 的单聊 Key 不参与。 */
    val groupMode: Boolean = false,
    val groupKeyA: String = "",
    val groupKeyB: String = "",
    val personaA: Persona = Persona(),
    val personaB: Persona = Persona(),
    /** 群聊设置里的「安全审查解除」：仅在群聊中追加 NSFW 提示词。 */
    val nsfwMode: Boolean = false,
    /** 群聊「回复轮数」：每个模型每次最多连续说几条（1–3，默认 3）。@ 点名不受影响。 */
    val groupRounds: Int = 3
)

class PrefsStore(private val ctx: Context) {

    private val apiKeyEnc = stringPreferencesKey("api_key_enc")
    private val apiKeyLegacy = stringPreferencesKey("api_key")
    private val ctxTokens = intPreferencesKey("context_tokens")
    private val thinking = booleanPreferencesKey("thinking")
    private val search = booleanPreferencesKey("search")
    private val dark = booleanPreferencesKey("dark")
    private val modelName = stringPreferencesKey("model_name")
    private val groupMode = booleanPreferencesKey("group_mode")
    private val groupKeyAEnc = stringPreferencesKey("group_key_a_enc")
    private val groupKeyBEnc = stringPreferencesKey("group_key_b_enc")
    private val personaAName = stringPreferencesKey("persona_a_name")
    private val personaACall = stringPreferencesKey("persona_a_call")
    private val personaADesc = stringPreferencesKey("persona_a_desc")
    private val personaBName = stringPreferencesKey("persona_b_name")
    private val personaBCall = stringPreferencesKey("persona_b_call")
    private val personaBDesc = stringPreferencesKey("persona_b_desc")
    private val nsfwMode = booleanPreferencesKey("nsfw_mode")
    private val groupRounds = intPreferencesKey("group_rounds")

    val flow: Flow<AppSettings> = ctx.store.data.map {
        val enc = it[apiKeyEnc].orEmpty()
        val plain = it[apiKeyLegacy].orEmpty()
        AppSettings(
            apiKey = if (enc.isNotBlank()) KeyCrypto.decrypt(enc) else plain,
            contextTokens = it[ctxTokens] ?: 131072,
            thinking = it[thinking] ?: false,
            search = it[search] ?: false,
            dark = it[dark] ?: false,
            modelName = it[modelName]?.takeIf { n -> n.isNotBlank() },
            groupMode = it[groupMode] ?: false,
            groupKeyA = KeyCrypto.decrypt(it[groupKeyAEnc].orEmpty()),
            groupKeyB = KeyCrypto.decrypt(it[groupKeyBEnc].orEmpty()),
            personaA = Persona(
                name = it[personaAName].orEmpty(),
                callUser = it[personaACall].orEmpty(),
                desc = it[personaADesc].orEmpty()
            ),
            personaB = Persona(
                name = it[personaBName].orEmpty(),
                callUser = it[personaBCall].orEmpty(),
                desc = it[personaBDesc].orEmpty()
            ),
            nsfwMode = it[nsfwMode] ?: false,
            groupRounds = (it[groupRounds] ?: 3).coerceIn(1, 3)
        )
    }.flowOn(Dispatchers.IO)

    /** 老版本明文 Key 迁移到加密存储。 */
    suspend fun migrateLegacy() {
        ctx.store.edit { p ->
            val legacy = p[apiKeyLegacy]
            if (!legacy.isNullOrBlank()) {
                p[apiKeyEnc] = KeyCrypto.encrypt(legacy)
                p.remove(apiKeyLegacy)
            }
        }
    }

    suspend fun setApiKey(v: String) {
        val enc = withContext(Dispatchers.IO) { KeyCrypto.encrypt(v.trim()) }
        ctx.store.edit {
            it[apiKeyEnc] = enc
            it.remove(apiKeyLegacy)
        }
    }

    suspend fun setContextTokens(v: Int) {
        ctx.store.edit { it[ctxTokens] = v }
    }

    suspend fun setThinking(v: Boolean) {
        ctx.store.edit { it[thinking] = v }
    }

    suspend fun setSearch(v: Boolean) {
        ctx.store.edit { it[search] = v }
    }

    suspend fun setDark(v: Boolean) {
        ctx.store.edit { it[dark] = v }
    }

    suspend fun setModelName(v: String) {
        ctx.store.edit { it[modelName] = v }
    }

    suspend fun setGroupMode(v: Boolean) {
        ctx.store.edit { it[groupMode] = v }
    }

    suspend fun setGroupKeyA(v: String) {
        val enc = withContext(Dispatchers.IO) { KeyCrypto.encrypt(v.trim()) }
        ctx.store.edit { it[groupKeyAEnc] = enc }
    }

    suspend fun setGroupKeyB(v: String) {
        val enc = withContext(Dispatchers.IO) { KeyCrypto.encrypt(v.trim()) }
        ctx.store.edit { it[groupKeyBEnc] = enc }
    }

    suspend fun setPersonaA(v: Persona) {
        ctx.store.edit {
            it[personaAName] = v.name
            it[personaACall] = v.callUser
            it[personaADesc] = v.desc
        }
    }

    suspend fun setPersonaB(v: Persona) {
        ctx.store.edit {
            it[personaBName] = v.name
            it[personaBCall] = v.callUser
            it[personaBDesc] = v.desc
        }
    }

    suspend fun setNsfwMode(v: Boolean) {
        ctx.store.edit { it[nsfwMode] = v }
    }

    suspend fun setGroupRounds(v: Int) {
        ctx.store.edit { it[groupRounds] = v.coerceIn(1, 3) }
    }
}
