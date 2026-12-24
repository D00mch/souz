package ru.souz.backend.keys.service

import io.ktor.client.HttpClient
import io.ktor.http.HttpStatusCode
import java.security.MessageDigest
import java.time.Clock
import java.util.HexFormat
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import ru.souz.backend.config.NamedLlmModel
import ru.souz.backend.config.serverUri
import ru.souz.backend.http.BackendV1Exception
import ru.souz.backend.settings.service.BackendSettingsProvider
import ru.souz.backend.storage.postgres.PostgresModelConnections
import ru.souz.db.AesGcmSecretCodec
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.LLMRequest
import ru.souz.llms.LLMResponse
import ru.souz.llms.LlmProvider
import ru.souz.llms.openai.OpenAICompatibleChatAPI
import ru.souz.llms.restJsonMapper

class ModelConnectionDraft(
    val baseUrl: String,
    val modelId: String,
    val apiKey: String,
    val disableThinking: Boolean = false,
    val receipt: String? = null,
)

data class ModelConnection(
    val id: UUID,
    val alias: String,
    val baseUrl: String,
    val modelId: String,
    val disableThinking: Boolean,
)

private class StoredConnection(val owner: String, val alias: String, val draft: ModelConnectionDraft)

class ModelConnections(
    private val store: PostgresModelConnections,
    private val masterKey: String,
    private val client: HttpClient,
    private val settings: BackendSettingsProvider,
    private val clock: Clock,
) {
    suspend fun list(owner: String) = store.list(owner)

    suspend fun contains(owner: String, alias: String) = store.encryptedConnection(owner, alias) != null

    suspend fun delete(owner: String, id: UUID) {
        if (!store.delete(owner, id)) missing()
    }

    suspend fun check(owner: String, id: UUID) {
        val (model, encrypted) = store.get(owner, id) ?: missing()
        probe(decrypt(owner, model.alias, encrypted))
    }

    suspend fun checkDraft(owner: String, input: ModelConnectionDraft): String {
        val draft = normalize(input)
        probe(draft)
        return signCheck(owner, draft, clock.instant().plusSeconds(300).epochSecond)
    }

    // Any replica can confirm the same owner and draft without retaining keys between requests.
    private fun signCheck(owner: String, draft: ModelConnectionDraft, expires: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(masterKey.toByteArray(), mac.algorithm))
        val data = restJsonMapper.writeValueAsBytes(listOf("model-check-v1", owner, expires, draft))
        return "$expires.${HexFormat.of().formatHex(mac.doFinal(data))}"
    }

    internal suspend fun resolve(owner: String, alias: String, snapshot: String?): NamedLlmModel.OpenAI? {
        val encrypted = snapshot ?: store.encryptedConnection(owner, alias) ?: return null
        val draft = decrypt(owner, alias, encrypted)
        return NamedLlmModel.OpenAI(
            draft.modelId, draft.baseUrl, draft.apiKey,
            parameters = parameters(draft.disableThinking),
            encryptedConnection = encrypted,
        )
    }

    private fun decrypt(owner: String, alias: String, encrypted: String): ModelConnectionDraft {
        val stored = try {
            restJsonMapper.readValue(AesGcmSecretCodec.decrypt(masterKey, encrypted), StoredConnection::class.java)
        } catch (_: Exception) {
            throw BackendV1Exception(HttpStatusCode.InternalServerError, "connection_unreadable", "Cannot read model connection.")
        }
        if (stored.owner != owner || stored.alias != alias) missing()
        return stored.draft
    }

    suspend fun save(owner: String, id: UUID?, draft: ModelConnectionDraft): ModelConnection {
        val existing = id?.let { store.get(owner, it)?.first ?: missing() }
        val checked = normalize(draft)
        val receipt = draft.receipt
        if (receipt == null) {
            probe(checked)
        } else {
            val expires = receipt.substringBefore('.').toLongOrNull()
            if (expires == null || expires <= clock.instant().epochSecond ||
                !MessageDigest.isEqual(signCheck(owner, checked, expires).toByteArray(), receipt.toByteArray())
            ) reject("connection_check_required")
        }
        val uuid = id ?: UUID.randomUUID()
        val label = checked.modelId.lowercase().replace(Regex("[^a-z0-9.-]+"), "-").take(65)
        val model = ModelConnection(uuid, existing?.alias ?: "external-$label-$uuid", checked.baseUrl, checked.modelId, checked.disableThinking)
        val payload = restJsonMapper.writeValueAsString(StoredConnection(owner, model.alias, checked))
        val encrypted = AesGcmSecretCodec.encrypt(masterKey, payload)
        if (!store.save(owner, model, encrypted, create = id == null)) {
            if (id == null) throw BackendV1Exception(HttpStatusCode.Conflict, "connection_conflict", "Connection already exists.")
            missing()
        }
        return model
    }

    private fun normalize(input: ModelConnectionDraft): ModelConnectionDraft {
        val base = input.baseUrl.trim().trimEnd('/')
        if (base.length > 1024) reject("invalid_url")
        val uri = runCatching { base.serverUri() }.getOrElse { reject("invalid_url") }
        if (uri.path.endsWith("/chat/completions") || uri.path.split('/').any { it == "." || it == ".." }) reject("invalid_url")
        val key = input.apiKey.trim()
        val model = input.modelId.trim()
        if (key.length !in 1..4096 || key.any { it !in '!'..'~' }) reject("invalid_key")
        if (model.length !in 1..200 || model.any { it.isWhitespace() || it.isISOControl() }) reject("invalid_model")
        return ModelConnectionDraft(base, model, key, input.disableThinking)
    }

    private suspend fun probe(draft: ModelConnectionDraft) {
        val api = OpenAICompatibleChatAPI(
            provider = LlmProvider.OPENAI, settingsProvider = settings, client = client,
            baseUrl = draft.baseUrl, apiKey = draft.apiKey, requestParameters = parameters(draft.disableThinking),
            timeoutMillis = 20_000, redactErrors = true,
        )
        val response = api.message(LLMRequest.Chat(
            model = draft.modelId,
            messages = listOf(LLMRequest.Message(LLMMessageRole.user, "Reply with OK.")),
            maxTokens = 32,
        ))
        if (response is LLMResponse.Chat.Error) reject(when (response.status) {
            -1 -> if (draft.baseUrl.startsWith("http://")) "https_required" else "provider_unreachable"
            401 -> "provider_key_rejected"
            402 -> "provider_balance"
            403 -> "provider_access_denied"
            404 -> "provider_model_missing"
            429 -> "provider_rate_limit"
            in 500..599 -> "provider_unavailable"
            else -> "provider_rejected"
        })
        val choice = (response as? LLMResponse.Chat.Ok)?.choices?.firstOrNull() ?: reject("provider_invalid_response")
        // A reasoning model can spend the entire probe budget before emitting visible text.
        if (choice.message.role != LLMMessageRole.assistant ||
            (choice.message.content.isBlank() && choice.finishReason != LLMResponse.FinishReason.length)
        ) reject("provider_invalid_response")
    }

    private fun parameters(disableThinking: Boolean) =
        if (disableThinking) """{"thinking":{"type":"disabled"}}""" else null

    private fun reject(code: String): Nothing =
        throw BackendV1Exception(HttpStatusCode.BadRequest, code, "Model connection check failed.")

    private fun missing(): Nothing =
        throw BackendV1Exception(HttpStatusCode.NotFound, "connection_not_found", "Model connection not found.")
}
