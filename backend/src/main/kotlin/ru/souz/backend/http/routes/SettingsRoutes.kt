package ru.souz.backend.http.routes

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import ru.souz.backend.http.BackendHttpDependencies
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.backend.http.BackendOpenApiSchemas
import ru.souz.backend.http.BackendOpenApiTags
import ru.souz.backend.http.BackendV1SettingsResponse
import ru.souz.backend.http.BackendV1SettingsPatchRequest
import ru.souz.backend.http.BackendV1McpServerDto
import ru.souz.backend.http.describeV1
import ru.souz.backend.http.jsonBody
import ru.souz.backend.http.jsonResponse
import ru.souz.backend.http.receiveOrV1BadRequest
import ru.souz.backend.http.requireJsonContentV1
import ru.souz.backend.http.requireUserIdFromTrustedProxy
import ru.souz.backend.http.toDto
import ru.souz.backend.http.toUserMcpServer
import ru.souz.backend.http.toUserSettingsOverrides
import ru.souz.backend.http.v1ErrorResponses
import ru.souz.mcp.McpConnectionCheck

internal data class McpCheckRequest(val serverId: String, val server: BackendV1McpServerDto)
internal data class McpCheckResponse(val status: McpConnectionCheck)
internal data class McpAuthorizeResponse(val authorizationUrl: String)

internal fun Route.settingsRoutes(deps: BackendHttpDependencies) {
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

    post(BackendHttpRoutes.MCP_CHECK) {
        val userId = call.requireUserIdFromTrustedProxy()
        call.requireJsonContentV1()
        val request = call.receiveOrV1BadRequest<McpCheckRequest>()
        val status = deps.userSettingsService.checkMcpServer(userId, request.serverId, request.server.toUserMcpServer())
        call.respond(McpCheckResponse(status))
    }.describeV1(
        operationId = "checkMcpConnection",
        tag = BackendOpenApiTags.SETTINGS,
        summary = "Check access to an MCP server",
        description = "Initializes and closes an MCP session using the trusted owner's settings policy. Does not save settings or call tools.",
    ) {
        requestBody {
            jsonBody<McpCheckRequest>(description = "Candidate MCP server and its ID.")
        }
        responses {
            jsonResponse<McpCheckResponse>(HttpStatusCode.OK, "Connection check result.")
            v1ErrorResponses(HttpStatusCode.BadRequest)
        }
    }

    post(BackendHttpRoutes.MCP_AUTHORIZE) {
        val userId = call.requireUserIdFromTrustedProxy()
        call.requireJsonContentV1()
        val request = call.receiveOrV1BadRequest<McpCheckRequest>()
        val url = deps.userSettingsService.authorizeMcpServer(userId, request.serverId, request.server.toUserMcpServer())
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respond(McpAuthorizeResponse(url))
    }.describeV1(
        operationId = "authorizeMcpConnection",
        tag = BackendOpenApiTags.SETTINGS,
        summary = "Start OAuth for an MCP server",
        description = "Returns a browser sign-in link for the trusted owner and this connection without saving settings.",
    ) {
        requestBody {
            jsonBody<McpCheckRequest>(description = "Enabled candidate MCP server with oauthProvider and its ID.")
        }
        responses {
            jsonResponse<McpAuthorizeResponse>(HttpStatusCode.OK, "Short-lived authorization link.")
            v1ErrorResponses(HttpStatusCode.BadRequest)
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
