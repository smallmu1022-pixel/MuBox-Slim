package com.mubox.app.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppUpdaterFileNameTest {

    @Test
    fun normalAssetNamePasses() {
        assertEquals(
            "MuBox-Slim-1.3.0.apk",
            AppUpdater.sanitizeUpdateFileName("MuBox-Slim-1.3.0.apk")
        )
    }

    @Test
    fun pathTraversalIsStrippedToBaseName() {
        assertEquals("evil.apk", AppUpdater.sanitizeUpdateFileName("../../evil.apk"))
        assertEquals("evil.apk", AppUpdater.sanitizeUpdateFileName("..\\..\\evil.apk"))
    }

    @Test
    fun invalidNamesRejected() {
        assertNull(AppUpdater.sanitizeUpdateFileName(""))
        assertNull(AppUpdater.sanitizeUpdateFileName(".."))
        assertNull(AppUpdater.sanitizeUpdateFileName("update.zip"))
        assertNull(AppUpdater.sanitizeUpdateFileName(".apk"))
        assertNull(AppUpdater.sanitizeUpdateFileName(".hidden.apk"))
        assertNull(AppUpdater.sanitizeUpdateFileName("a".repeat(200) + ".apk"))
    }
}
