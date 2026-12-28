package ru.souz.ui.host

interface WindowsSpeechModelHost {
    fun isInstalled(): Boolean
    suspend fun install()
}
