package ru.souz.backend.settings.repository

interface BackendServerPreferenceStore {
    /** One consistent snapshot, including legacy deployments with only some fields persisted. */
    var codexState: Map<String, String>
}
