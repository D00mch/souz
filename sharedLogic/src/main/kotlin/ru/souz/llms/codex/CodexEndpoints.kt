package ru.souz.llms.codex

class CodexEndpoints(baseUrl: String = "https://chatgpt.com", authBaseUrl: String = "https://auth.openai.com") {
    val baseUrl = baseUrl.trimEnd('/')
    val authBaseUrl = authBaseUrl.trimEnd('/')
    val responsesUrl = "${this.baseUrl}/backend-api/codex/responses"
    val tokenUrl = "${this.authBaseUrl}/oauth/token"
}
