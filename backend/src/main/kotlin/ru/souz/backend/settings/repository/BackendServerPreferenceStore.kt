package ru.souz.backend.settings.repository

interface BackendServerPreferenceStore {
    /** One complete server login or its rejection fingerprint. Empty until the first write. */
    var codexState: Map<String, String>
}
