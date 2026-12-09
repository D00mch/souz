package ru.souz.backend.http

import com.fasterxml.jackson.databind.DeserializationFeature
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.readBuffer
import java.time.DateTimeException
import java.time.ZoneId
import java.util.IllformedLocaleException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray
import ru.souz.backend.common.BackendLlmSupport
import ru.souz.backend.settings.service.UserSettingsLimits
import ru.souz.backend.settings.service.UserSettingsOverrides
import ru.souz.backend.settings.model.UserMcpServer
import ru.souz.llms.LlmProvider
import ru.souz.llms.ModelResolution
import ru.souz.llms.resolveChatModel
import ru.souz.llms.restJsonMapper

internal suspend inline fun <reified T : Any> ApplicationCall.receiveOrV1BadRequest(): T =
    receiveOrRequestError(::invalidV1Request)

internal suspend inline fun <reified T : Any> ApplicationCall.receiveOrBadRequest(): T =
    receiveOrRequestError(::badRequestV1)

/** Bound settings and onboarding input before JSON decoding, including chunked requests. */
internal suspend inline fun <reified T : Any> ApplicationCall.receiveSettingsBody(): T {
    if ((request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0) > UserSettingsLimits.MAX_BODY_BYTES) {
        throw settingsPayloadTooLarge()
    }
    val bytes = receiveChannel().readBuffer(UserSettingsLimits.MAX_BODY_BYTES + 1).use { it.readByteArray() }
    if (bytes.size > UserSettingsLimits.MAX_BODY_BYTES) throw settingsPayloadTooLarge()
    return try {
        restJsonMapper.readerFor(T::class.java).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue<T>(bytes)
            ?: throw invalidV1Request("Invalid settings payload.")
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        throw invalidV1Request("Invalid settings payload.")
    }
}

internal fun settingsPayloadTooLarge() = BackendV1Exception(
    HttpStatusCode.PayloadTooLarge, "settings_payload_too_large",
    "Settings request body must not exceed ${UserSettingsLimits.MAX_BODY_BYTES} bytes.",
)

internal fun BackendV1SettingsPatchRequest.toUserSettingsOverrides(namedModels: Set<String> = emptySet()): UserSettingsOverrides =
    UserSettingsOverrides(
        defaultModel = defaultModel?.let { parseModel(it, fieldName = "defaultModel", namedModels = namedModels) },
        temperature = temperature?.takeIf { it.isFinite() }
            ?: temperature?.let { throw invalidV1Request("temperature must be finite.") },
        locale = locale?.let { parseLocale(it, fieldName = "locale") },
        timeZone = timeZone?.let { parseTimeZone(it, fieldName = "timeZone") },
        systemPrompt = systemPrompt?.trim()?.takeIf { it.isNotEmpty() },
        enabledTools = parseEnabledTools(enabledTools),
        showToolEvents = showToolEvents,
        streamingMessages = streamingMessages,
        narrateSteps = narrateSteps,
        intermediateMessages = intermediateMessages,
        interfaceLanguage = interfaceLanguage?.let { parseInterfaceLanguage(it, fieldName = "interfaceLanguage") },
        requestTimeoutMillis = requestTimeoutMillis?.let {
            parseRequestTimeoutMillis(it, fieldName = "requestTimeoutMillis")
        },
        useFewShotExamples = useFewShotExamples,
        mcp = mcp?.mapValues { (_, server) ->
            UserMcpServer(
                enabled = server.enabled,
                description = server.description,
                url = server.url,
                authProfile = server.authProfile,
            )
        },
    )

internal fun BackendV1OnboardingCompleteRequest.toUserSettingsOverrides(namedModels: Set<String> = emptySet()): UserSettingsOverrides =
    UserSettingsOverrides(
        defaultModel = defaultModel?.let { parseModel(it, fieldName = "defaultModel", namedModels = namedModels) },
        locale = locale?.let { parseLocale(it, fieldName = "locale") },
        timeZone = timeZone?.let { parseTimeZone(it, fieldName = "timeZone") },
        enabledTools = parseEnabledTools(enabledTools),
        showToolEvents = showToolEvents,
        streamingMessages = streamingMessages,
        narrateSteps = narrateSteps,
        interfaceLanguage = interfaceLanguage?.let { parseInterfaceLanguage(it, fieldName = "interfaceLanguage") },
        requestTimeoutMillis = requestTimeoutMillis?.let {
            parseRequestTimeoutMillis(it, fieldName = "requestTimeoutMillis")
        },
        useFewShotExamples = useFewShotExamples,
    )

internal fun BackendV1MessageOptionsRequest?.toUserSettingsOverrides(namedModels: Set<String> = emptySet()): UserSettingsOverrides =
    UserSettingsOverrides(
        defaultModel = this?.model?.let { parseModel(it, fieldName = "options.model", namedModels = namedModels) },
        temperature = this?.temperature?.takeIf { it.isFinite() }
            ?: this?.temperature?.let { throw invalidV1Request("options.temperature must be finite.") },
        locale = this?.locale?.let { parseLocale(it, fieldName = "options.locale") },
        timeZone = this?.timeZone?.let { parseTimeZone(it, fieldName = "options.timeZone") },
        systemPrompt = this?.systemPrompt?.trim()?.takeIf { it.isNotEmpty() },
    )

internal fun parseModel(rawModel: String, fieldName: String, namedModels: Set<String> = emptySet()): String {
    if (rawModel.trim() in namedModels) return rawModel.trim()
    return when (
        val resolution = resolveChatModel(
            rawModel = rawModel,
            supportedProviders = BackendLlmSupport.chatProviders,
        )
    ) {
        is ModelResolution.Resolved -> resolution.value.alias
        is ModelResolution.Unknown -> throw invalidV1Request("$fieldName must be a known model alias or configured name.")
        is ModelResolution.Ambiguous -> throw invalidV1Request(
            "$fieldName is ambiguous; use a model enum name."
        )
        is ModelResolution.UnsupportedProvider -> {
            if (resolution.provider == LlmProvider.GIGA) {
                throw invalidV1Request(BackendLlmSupport.GIGA_UNSUPPORTED_MESSAGE)
            }
            throw invalidV1Request("$fieldName uses an unsupported provider.")
        }
    }
}

internal fun parseLocale(rawLocale: String, fieldName: String): Locale =
    try {
        Locale.Builder()
            .setLanguageTag(rawLocale.trim())
            .build()
            .takeIf(Locale::isRecognizedLocaleTag)
            ?: throw invalidV1Request("$fieldName must be a valid locale.")
    } catch (_: IllformedLocaleException) {
        throw invalidV1Request("$fieldName must be a valid locale.")
    }

private fun Locale.isRecognizedLocaleTag(): Boolean =
    language.isNotBlank() &&
        !language.equals(UNDEFINED_LANGUAGE, ignoreCase = true) &&
        !getDisplayLanguage(Locale.ENGLISH).equals(language, ignoreCase = true)

internal fun parseTimeZone(rawTimeZone: String, fieldName: String): ZoneId =
    try {
        ZoneId.of(rawTimeZone.trim())
    } catch (_: DateTimeException) {
        throw invalidV1Request("$fieldName must be a valid time zone.")
    }

internal fun parseInterfaceLanguage(rawInterfaceLanguage: String, fieldName: String): String =
    when (rawInterfaceLanguage.trim().lowercase()) {
        "en" -> "en"
        "ru" -> "ru"
        else -> throw invalidV1Request("$fieldName must be one of: en, ru.")
    }

internal fun parseRequestTimeoutMillis(rawRequestTimeoutMillis: Long, fieldName: String): Long =
    rawRequestTimeoutMillis.takeIf { it >= MIN_REQUEST_TIMEOUT_MILLIS }
        ?: throw invalidV1Request("$fieldName must be at least $MIN_REQUEST_TIMEOUT_MILLIS.")

private suspend inline fun <reified T : Any> ApplicationCall.receiveOrRequestError(
    crossinline errorFactory: (String) -> RuntimeException,
): T =
    try {
        receive<T>()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw errorFactory("Invalid payload: ${e.message ?: "request body cannot be parsed."}")
    }

private fun parseEnabledTools(names: List<String>?): Set<String>? {
    UserSettingsLimits.validateEnabledTools(names)
    return names?.mapTo(linkedSetOf()) { name ->
        name.trim().takeIf { it.isNotEmpty() }
            ?: throw invalidV1Request("enabledTools must not contain blank values.")
    }
}

private const val UNDEFINED_LANGUAGE = "und"
private const val MIN_REQUEST_TIMEOUT_MILLIS = 1_000L
