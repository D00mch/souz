package ru.souz.backend.http.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.CancellationException
import ru.souz.backend.http.BackendHttpDependencies
import ru.souz.backend.http.BackendHttpRoutes.MODEL_CONNECTION
import ru.souz.backend.http.BackendHttpRoutes.MODEL_CONNECTIONS
import ru.souz.backend.http.BackendOpenApiSchemas
import ru.souz.backend.http.BackendOpenApiTags
import ru.souz.backend.http.describeV1
import ru.souz.backend.http.emptyResponse
import ru.souz.backend.http.invalidV1Request
import ru.souz.backend.http.jsonBody
import ru.souz.backend.http.jsonResponse
import ru.souz.backend.http.requireConnectionId
import ru.souz.backend.http.requireJsonContentV1
import ru.souz.backend.http.requireUserIdFromTrustedProxy
import ru.souz.backend.http.uuidPathParameter
import ru.souz.backend.http.v1ErrorResponses
import ru.souz.backend.keys.service.ModelConnection
import ru.souz.backend.keys.service.ModelConnectionDraft

internal data class ModelConnectionCheck(val receipt: String)
internal data class ModelConnectionList(val items: List<ModelConnection>)

private suspend fun ApplicationCall.draft(): ModelConnectionDraft {
    requireJsonContentV1()
    return try {
        receive<ModelConnectionDraft>()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        throw invalidV1Request("Invalid model connection payload.")
    }
}

internal fun Route.modelConnectionRoutes(deps: BackendHttpDependencies) {
    val service = deps.modelConnections
    val tag = BackendOpenApiTags.PROVIDER_KEYS
    get(MODEL_CONNECTIONS) {
        call.respond(ModelConnectionList(service.list(call.requireUserIdFromTrustedProxy())))
    }.describeV1("listModelConnections", tag, "List personal model connections",
        "Lists only the owner's editable models. Deployment selections appear in bootstrap.") {
        responses {
            jsonResponse<ModelConnectionList>(HttpStatusCode.OK, "Connections without credentials.")
            v1ErrorResponses()
        }
    }

    post("$MODEL_CONNECTIONS/check") {
        call.respond(ModelConnectionCheck(service.checkDraft(call.requireUserIdFromTrustedProxy(), call.draft())))
    }.describeV1("checkModelConnectionDraft", tag, "Check a candidate model", "Runs a short chat request without saving.") {
        requestBody { jsonBody<ModelConnectionDraft>("Candidate connection.", schemaTransform = BackendOpenApiSchemas::modelConnection) }
        responses {
            jsonResponse<ModelConnectionCheck>(HttpStatusCode.OK, "Valid for five minutes for this owner and draft.")
            v1ErrorResponses(HttpStatusCode.BadRequest)
        }
    }

    post("$MODEL_CONNECTION/check") {
        service.check(call.requireUserIdFromTrustedProxy(), call.requireConnectionId())
        call.respond(HttpStatusCode.NoContent)
    }.describeV1("checkModelConnection", tag, "Check a saved model", "Probes the owner's current configuration.") {
        parameters { uuidPathParameter("connectionId", "Connection identifier.") }
        responses {
            emptyResponse(HttpStatusCode.NoContent, "The model responded.")
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound)
        }
    }

    post(MODEL_CONNECTIONS) {
        call.respond(service.save(call.requireUserIdFromTrustedProxy(), null, call.draft()))
    }.describeV1("addModelConnection", tag, "Add a model connection", "Supply the check receipt to save the same draft without another probe. Omitting it runs a probe.") {
        requestBody { jsonBody<ModelConnectionDraft>("New connection.", schemaTransform = BackendOpenApiSchemas::modelConnection) }
        responses {
            jsonResponse<ModelConnection>(HttpStatusCode.OK, "Saved connection.")
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.Conflict)
        }
    }

    put(MODEL_CONNECTION) {
        call.respond(service.save(call.requireUserIdFromTrustedProxy(), call.requireConnectionId(), call.draft()))
    }.describeV1("updateModelConnection", tag, "Replace a model connection", "Requires a key. Supply a check receipt to skip a second probe. Failed checks preserve the previous connection.") {
        parameters { uuidPathParameter("connectionId", "Connection identifier.") }
        requestBody { jsonBody<ModelConnectionDraft>("Replacement connection.", schemaTransform = BackendOpenApiSchemas::modelConnection) }
        responses {
            jsonResponse<ModelConnection>(HttpStatusCode.OK, "Updated connection.")
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound)
        }
    }

    delete(MODEL_CONNECTION) {
        service.delete(call.requireUserIdFromTrustedProxy(), call.requireConnectionId())
        call.respond(HttpStatusCode.NoContent)
    }.describeV1("deleteModelConnection", tag, "Remove a model connection", "Deletes a model owned by the current user.") {
        parameters { uuidPathParameter("connectionId", "Connection identifier.") }
        responses {
            emptyResponse(HttpStatusCode.NoContent, "Connection removed.")
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound)
        }
    }
}
