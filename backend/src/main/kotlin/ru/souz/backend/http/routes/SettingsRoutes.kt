package ru.souz.backend.http.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import ru.souz.backend.http.BackendHttpDependencies
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.backend.http.BackendOpenApiSchemas
import ru.souz.backend.http.BackendOpenApiTags
import ru.souz.backend.http.BackendV1SettingsResponse
import ru.souz.backend.http.BackendV1SettingsPatchRequest
import ru.souz.backend.http.describeV1
import ru.souz.backend.http.jsonBody
import ru.souz.backend.http.jsonResponse
import ru.souz.backend.http.receiveOrV1BadRequest
import ru.souz.backend.http.requireJsonContentV1
import ru.souz.backend.http.requireUserIdFromTrustedProxy
import ru.souz.backend.http.toDto
import ru.souz.backend.http.toUserSettingsOverrides
import ru.souz.backend.http.v1ErrorResponses

internal data class SkillInventoryItem(val id: String, val description: String)
internal data class SkillInventoryResponse(val items: List<SkillInventoryItem>)

internal fun Route.settingsRoutes(deps: BackendHttpDependencies) {
    get(BackendHttpRoutes.SKILLS) {
        val userId = call.requireUserIdFromTrustedProxy()
        val entries = deps.skillBundleProvider.listSkillDescriptions(userId)
        call.respond(SkillInventoryResponse(entries.entries
            .sortedBy { it.key.value }
            .map { (id, description) -> SkillInventoryItem(id.value, description) }))
    }.describeV1(
        operationId = "listInstalledSkills",
        tag = BackendOpenApiTags.SETTINGS,
        summary = "List installed file-based skills",
        description = "Lists skill IDs and descriptions for the trusted owner's runtime storage, including disabled skills.",
    ) {
        responses {
            jsonResponse<SkillInventoryResponse>(HttpStatusCode.OK, "Installed file-based skills.")
            v1ErrorResponses()
        }
    }

    get(BackendHttpRoutes.SETTINGS) {
        val settings = deps.userSettingsService.get(call.requireUserIdFromTrustedProxy())
        call.respond(BackendV1SettingsResponse(settings.toDto()))
    }.describeV1(
        operationId = "getUserSettings",
        tag = BackendOpenApiTags.SETTINGS,
        summary = "Get user settings",
        description = "Returns the effective public settings for the trusted user.",
    ) {
        responses {
            jsonResponse<BackendV1SettingsResponse>(HttpStatusCode.OK, "Effective user settings.")
            v1ErrorResponses()
        }
    }

    patch(BackendHttpRoutes.SETTINGS) {
        call.requireJsonContentV1()
        val request = call.receiveOrV1BadRequest<BackendV1SettingsPatchRequest>()
        val settings = deps.userSettingsService.patch(
            userId = call.requireUserIdFromTrustedProxy(),
            overrides = request.toUserSettingsOverrides(deps.userSettingsService.namedModelNames),
        )
        call.respond(BackendV1SettingsResponse(settings.toDto()))
    }.describeV1(
        operationId = "patchUserSettings",
        tag = BackendOpenApiTags.SETTINGS,
        summary = "Update user settings",
        description = "Applies the supplied public setting overrides and returns the resulting effective settings.",
    ) {
        requestBody {
            jsonBody<BackendV1SettingsPatchRequest>(
                description = "Settings fields to update; omitted fields are left unchanged.",
                schemaTransform = BackendOpenApiSchemas::settingsPatch,
            )
        }
        responses {
            jsonResponse<BackendV1SettingsResponse>(HttpStatusCode.OK, "Updated effective user settings.")
            v1ErrorResponses(HttpStatusCode.BadRequest)
        }
    }
}
