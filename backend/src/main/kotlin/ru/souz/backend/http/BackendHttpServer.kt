package ru.souz.backend.http

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.openapi.Components
import io.ktor.openapi.JsonSchema
import io.ktor.openapi.JsonType
import io.ktor.openapi.OpenApiInfo
import io.ktor.openapi.SecuritySchemeIn
import io.ktor.openapi.reflect.ReflectionJsonSchemaInference
import io.ktor.serialization.jackson.jackson
import io.ktor.server.application.Application
import ru.souz.backend.client.ClientContractException
import ru.souz.backend.http.routes.ClientRestError
import ru.souz.backend.http.routes.isClientRestRequest
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.plugins.swagger.swaggerUI
import io.ktor.server.request.path
import io.ktor.server.request.httpMethod
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.routing.routingRoot
import io.ktor.server.routing.openapi.OpenApiDocSource
import io.ktor.server.routing.openapi.registerApiKeySecurityScheme
import io.ktor.server.routing.openapi.registerBearerAuthSecurityScheme
import io.ktor.server.websocket.WebSockets
import java.net.InetSocketAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import ru.souz.backend.http.routes.v1Routes
import ru.souz.backend.http.routes.hookRoutes
import ru.souz.backend.http.routes.pluginRoutes
import ru.souz.backend.http.routes.PLUGIN_ADMIN_SECURITY
import ru.souz.backend.security.RequestIdentityPlugin
import ru.souz.skilloauth.impl.installSkillOAuthRoutes

/** Health-check response returned by `GET /health`. */
data class HealthResponse(
    val status: String,
    val model: String,
)

/** Root endpoint response describing the available backend routes. */
data class RootResponse(
    val service: String,
    val endpoints: List<String>,
)

/** Embedded Ktor server wrapper for the Souz backend HTTP API. */
internal class BackendHttpServer(
    private val dependencies: BackendHttpDependencies,
    private val bindAddress: InetSocketAddress,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(BackendHttpServer::class.java)
    private val server = embeddedServer(
        factory = Netty,
        host = bindAddress.hostString,
        port = bindAddress.port,
    ) {
        configureBackendHttpServer(dependencies)
    }
    private var startedAddress: InetSocketAddress? = null

    val address: InetSocketAddress
        get() = startedAddress ?: bindAddress

    fun start() {
        server.start(wait = false)
        startedAddress = bindAddress
        logger.info("Souz backend started on http://{}:{}", address.hostString, address.port)
    }

    override fun close() {
        server.stop(gracePeriodMillis = STOP_GRACE_PERIOD_MILLIS, timeoutMillis = STOP_TIMEOUT_MILLIS)
    }

    private companion object {
        const val STOP_GRACE_PERIOD_MILLIS = 500L
        const val STOP_TIMEOUT_MILLIS = 1_000L
    }
}

/** Installs backend HTTP routes into a Ktor application. */
internal fun Application.backendApplication(
    dependencies: BackendHttpDependencies,
) {
    configureBackendHttpServer(dependencies)
}

internal fun Application.configureBackendHttpServer(dependencies: BackendHttpDependencies) {
    val logger = LoggerFactory.getLogger("SouzBackendRoutes")

    install(ContentNegotiation) {
        jackson {
            registerKotlinModule()
            disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        }
    }
    install(MicrometerMetrics) {
        registry = dependencies.metrics.registry
        meterBinders = emptyList() // Backend resources own the JVM binders and their shutdown.
        registerDistributionStatisticConfig = false
        distinctNotRegisteredRoutes = false
        filter { it.request.path() != BackendHttpRoutes.HEALTH && it.request.path() != BackendHttpRoutes.METRICS }
        timers { call, cause ->
            tag("address", "backend")
            tag("throwable", if (cause == null) "none" else "error")
            tag("method", when (val method = call.request.httpMethod.value) {
                "GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE", "CONNECT" -> method
                else -> "OTHER"
            })
        }
    }
    install(WebSockets)
    install(StatusPages) {
        exception<BackendV1Exception> { call, cause ->
            if (call.isClientRestRequest()) {
                val code = if (cause.status == HttpStatusCode.Unauthorized) "unauthorized" else cause.code
                call.respond(cause.status, ClientRestError(code))
                return@exception
            }
            call.respond(
                cause.status,
                BackendV1ErrorEnvelope(
                    error = BackendV1Error(code = cause.code, message = cause.message),
                ),
            )
        }
        exception<Throwable> { call, cause ->
            if (cause is CancellationException) {
                throw cause
            }
            val isClientRest = call.isClientRestRequest()
            if (isClientRest && cause is ClientContractException) {
                val code = if (cause.code == "chat_not_found") "not_found" else cause.code
                val status = when (code) {
                    "not_found" -> HttpStatusCode.NotFound
                    "thread_unavailable" -> HttpStatusCode.ServiceUnavailable
                    "thread_closed", "idempotency_conflict" -> HttpStatusCode.Conflict
                    else -> HttpStatusCode.BadRequest
                }
                call.respond(status, ClientRestError(code))
                return@exception
            }
            logger.error("Unhandled backend request failure", cause)
            if (isClientRest) {
                call.respond(HttpStatusCode.InternalServerError, ClientRestError("internal_error"))
            } else if (BackendHttpRoutes.isV1Path(call.request.path())) {
                call.respond(
                    HttpStatusCode.InternalServerError,
                    BackendV1ErrorEnvelope(
                        error = BackendV1Error(
                            code = "internal_error",
                            message = "Internal server error.",
                        ),
                    ),
                )
            } else {
                call.respond(HttpStatusCode.InternalServerError, ErrorResponse("Internal server error."))
            }
        }
    }
    install(RequestIdentityPlugin) {
        trustedProxyToken = dependencies.trustedProxyToken
        ensureUser = dependencies.ensureTrustedUser
        handlesOwnIdentity = { it.isClientRestRequest() }
    }
    registerApiKeySecurityScheme(
        name = "hookBearer",
        keyName = "Authorization",
        keyLocation = SecuritySchemeIn.HEADER,
        description = "Bearer <per-hook secret>, or provider token when required by the hook verifier. Custom verifier authentication is defined in hook.yaml; trusted-proxy identity is never used.",
    )
    registerBearerAuthSecurityScheme(
        name = PLUGIN_ADMIN_SECURITY,
        description = "Bearer <SOUZ_PLUGINS_ADMIN_TOKEN>. Separate operator credential; user and proxy credentials do not grant access.",
    )
    registerApiKeySecurityScheme(
        name = BackendOpenApiSecurity.PROXY_AUTH_SCHEME,
        keyName = BackendOpenApiSecurity.PROXY_AUTH_HEADER,
        keyLocation = SecuritySchemeIn.HEADER,
        description = "Proxy-injected shared authentication credential. Clients must not invent or persist this value.",
    )
    registerApiKeySecurityScheme(
        name = BackendOpenApiSecurity.USER_IDENTITY_SCHEME,
        keyName = BackendOpenApiSecurity.USER_IDENTITY_HEADER,
        keyLocation = SecuritySchemeIn.HEADER,
        description = "Proxy-injected trusted user identity. It is an opaque identity value, not a client-selected user ID.",
    )

    routing {
        get(BackendHttpRoutes.METRICS) {
            val exposition = withContext(Dispatchers.IO) { dependencies.metrics.scrape() }
            call.respondText(exposition, ContentType.parse("text/plain; version=0.0.4; charset=utf-8"))
        }.describePublic(
            operationId = "getMetrics",
            tag = BackendOpenApiTags.SYSTEM,
            summary = "Scrape Prometheus metrics",
            description = "Trusted-network system route; restrict access at ingress. No end-user identity is required.",
        ) {
            responses {
                response(200) {
                    description = "Prometheus text exposition."
                    ContentType.Text.Plain { schema = JsonSchema(type = JsonType.STRING) }
                }
            }
        }

        get(BackendHttpRoutes.ROOT) {
            call.respondBackend(logger) {
                RootResponse(
                    service = "souz-backend",
                    endpoints = rootEndpoints,
                )
            }
        }.describePublic(
            operationId = "getRoot",
            tag = BackendOpenApiTags.SYSTEM,
            summary = "Get backend route index",
            description = "Returns the backend service name and its currently advertised endpoints.",
        ) {
            responses {
                jsonResponse<RootResponse>(HttpStatusCode.OK, "Backend service and endpoint index.")
                legacyErrorResponse()
            }
        }

        get(BackendHttpRoutes.HEALTH) {
            call.respondBackend(logger) {
                HealthResponse(status = "ok", model = dependencies.selectedModel())
            }
        }.describePublic(
            operationId = "getHealth",
            tag = BackendOpenApiTags.SYSTEM,
            summary = "Get backend health",
            description = "Returns process health and the currently selected model.",
        ) {
            responses {
                jsonResponse<HealthResponse>(HttpStatusCode.OK, "The backend is healthy.")
                legacyErrorResponse()
            }
        }

        get(BackendHttpRoutes.READY) {
            call.respond(if (dependencies.readinessProbe.isWritable()) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable)
        }.describePublic(
            operationId = "getReadiness",
            tag = BackendOpenApiTags.SYSTEM,
            summary = "Get backend readiness",
            description = "Readiness probe: 200 only when PostgreSQL confirms writes within 2 seconds; liveness uses health.",
        ) {
            responses {
                response(200) { description = "PostgreSQL is reachable and writable." }
                response(503) { description = "PostgreSQL is unavailable, read-only, or did not answer in time." }
            }
        }

        v1Routes(dependencies)
        hookRoutes(dependencies.hookService)
        pluginRoutes(dependencies.pluginAdministration)
        dependencies.skillOAuthGatewayImpl?.let { installSkillOAuthRoutes(it, BackendHttpRoutes.OAUTH_CALLBACK) }

        swaggerUI(BackendHttpRoutes.DOCS) {
            openapiVersion = "3.1.1"
            info = OpenApiInfo(
                title = "Souz Backend API",
                version = "1.0.0",
            )
            components = Components(schemas = BackendEventOpenApiSchemas.components)
            remotePath = "openapi.json"
            source = OpenApiDocSource.Routing(
                contentType = ContentType.Application.Json,
                schemaInference = ReflectionJsonSchemaInference.Default,
                routes = { routingRoot.descendants() },
            )
        }
    }
}

private val rootEndpoints = listOf(
    "GET ${BackendHttpRoutes.HEALTH}",
    "GET ${BackendHttpRoutes.READY}",
    "GET ${BackendHttpRoutes.METRICS}",
    "GET ${BackendHttpRoutes.DOCS}",
    "GET ${BackendHttpRoutes.BOOTSTRAP}",
    "GET ${BackendHttpRoutes.ONBOARDING_STATE}",
    "POST ${BackendHttpRoutes.ONBOARDING_COMPLETE}",
    "GET ${BackendHttpRoutes.SETTINGS}",
    "PATCH ${BackendHttpRoutes.SETTINGS}",
    "POST ${BackendHttpRoutes.MCP_CHECK}",
    "GET ${BackendHttpRoutes.MODEL_CONNECTIONS}",
    "POST ${BackendHttpRoutes.MODEL_CONNECTIONS}",
    "POST ${BackendHttpRoutes.MODEL_CONNECTIONS}/check",
    "POST ${BackendHttpRoutes.MODEL_CONNECTION}/check",
    "PUT ${BackendHttpRoutes.MODEL_CONNECTION}",
    "DELETE ${BackendHttpRoutes.MODEL_CONNECTION}",
    "GET ${BackendHttpRoutes.PROVIDER_KEYS}",
    "PUT ${BackendHttpRoutes.PROVIDER_KEY_PATTERN}",
    "DELETE ${BackendHttpRoutes.PROVIDER_KEY_PATTERN}",
    "GET ${BackendHttpRoutes.CHATS}",
    "POST ${BackendHttpRoutes.CHATS}",
    "PATCH ${BackendHttpRoutes.CHAT_TITLE_PATTERN}",
    "POST ${BackendHttpRoutes.CHAT_ARCHIVE_PATTERN}",
    "POST ${BackendHttpRoutes.CHAT_UNARCHIVE_PATTERN}",
    "GET ${BackendHttpRoutes.CHAT_MESSAGES_PATTERN}",
    "GET ${BackendHttpRoutes.CHAT_EVENTS_PATTERN}",
    "GET ${BackendHttpRoutes.CHAT_THREAD_PATTERN}",
    "POST ${BackendHttpRoutes.CHAT_MESSAGES_PATTERN}",
    "GET ${BackendHttpRoutes.CHAT_EXECUTION_PATTERN}",
    "POST ${BackendHttpRoutes.CHAT_CANCEL_ACTIVE_PATTERN}",
    "POST ${BackendHttpRoutes.CHAT_EXECUTION_CANCEL_PATTERN}",
    "POST ${BackendHttpRoutes.OPTION_ANSWER_PATTERN}",
    "WS ${BackendHttpRoutes.CHAT_WS_PATTERN}",
    "WS ${BackendHttpRoutes.WS}",
)
