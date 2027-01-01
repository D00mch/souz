package ru.souz.skilloauth.impl

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

/**
 * Installs the OAuth provider redirect callback. Deliberately takes plain parameters rather than
 * any `:backend`-internal dependency type, since `:skill-oauth-impl` must not depend on `:backend`.
 */
fun Route.installSkillOAuthRoutes(api: SkillOAuthGatewayImpl, callbackPath: String) {
    get(callbackPath) {
        val code = call.request.queryParameters["code"].takeUnless { "error" in call.request.queryParameters }
        val state = call.request.queryParameters["state"]
        if (state.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest, "Missing code or state.")
            return@get
        }
        when (val result = api.handleCallback(code, state)) {
            CallbackResult.Denied -> call.respond(HttpStatusCode.BadRequest, "Authorization was not granted.")
            is CallbackResult.Connected ->
                call.respondText("Connected to ${result.provider}. You can close this tab and return to the conversation.")

            CallbackResult.InvalidOrExpiredState ->
                call.respond(
                    HttpStatusCode.BadRequest,
                    "This authorization link has expired or was already used. Ask the assistant to start again.",
                )

            is CallbackResult.ExchangeFailed ->
                call.respond(HttpStatusCode.BadGateway, result.reason)
        }
    }
}
