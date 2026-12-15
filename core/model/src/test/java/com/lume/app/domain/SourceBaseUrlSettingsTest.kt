package com.lume.app.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class SourceBaseUrlSettingsTest {
    @Test
    fun baseUrlSettingEditsOnlyGenericAndBaoziSources() {
        val generic = SourceManifest(id = "demo", name = "Demo", engine = "generic", baseUrl = "https://old.example")
        assertEquals("https://new.example", generic.withSettings(mapOf("baseUrl" to "https://new.example")).baseUrl)
        val baozi = generic.copy(engine = "baozi")
        assertEquals("https://mirror.example", baozi.withSettings(mapOf("baseUrl" to "https://mirror.example")).baseUrl)
        val family = generic.copy(engine = "madara")
        assertEquals("https://old.example", family.withSettings(mapOf("baseUrl" to "https://new.example")).baseUrl)
    }

    @Test
    fun invalidBaseUrlSettingFailsWithFieldName() {
        val manifest = SourceManifest(id = "demo", name = "Demo", engine = "generic", baseUrl = "https://old.example")
        val error = runCatching { manifest.withSettings(mapOf("baseUrl" to "not-a-url")) }.exceptionOrNull()?.message.orEmpty()
        assertEquals("baseUrl: expected an http(s) URL with a host", error)
    }
}
