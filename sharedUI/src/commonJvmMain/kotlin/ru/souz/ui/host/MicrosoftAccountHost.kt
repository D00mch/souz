package ru.souz.ui.host

enum class MicrosoftAccountStatus {
    Unconfigured,
    Disconnected,
    Connected,
}

interface MicrosoftAccountHost {
    suspend fun status(): MicrosoftAccountStatus
    suspend fun connect()
    suspend fun disconnect()
}
