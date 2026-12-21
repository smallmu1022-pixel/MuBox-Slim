package com.mubox.app.repository

import com.mubox.app.model.ExportData
import com.mubox.app.model.ProfileExportData
import com.mubox.app.model.ProfileType
import com.mubox.app.model.ProfileUi
import com.mubox.app.model.SingBoxConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DataExportRepositoryTest {

    @Test
    fun `profile export completeness fails when any profile is skipped`() {
        val result = DataExportRepository.validateProfileExportCompleteness(3, 2)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("1 profile"))
    }

    @Test
    fun `profile export completeness succeeds when all profiles are exported`() {
        assertTrue(DataExportRepository.validateProfileExportCompleteness(3, 3).isSuccess)
    }

    @Test
    fun `backup keeps subscription and self-built nodes and drops settings`() {
        fun data(id: String, type: ProfileType) = ProfileExportData(
            profile = ProfileUi(id = id, name = id, type = type, url = null, lastUpdated = 0L, enabled = true),
            config = SingBoxConfig()
        )
        val cleaned = DataExportRepository.nodesOnly(
            ExportData(
                exportTime = 1L,
                appVersion = "test",
                profiles = listOf(
                    data("airport", ProfileType.Subscription),
                    data("manual", ProfileType.Imported),
                    data("local", ProfileType.LocalFile),
                    data("selfbuilt", ProfileType.Custom)
                ),
                activeProfileId = "manual",
                activeNodeId = "node1",
                profileNodeMemory = mapOf("airport" to "n1", "manual" to "n2"),
                profileAutoSelection = mapOf("airport" to true, "local" to true)
            )
        )
        assertEquals(listOf("airport", "manual", "local", "selfbuilt"), cleaned.profiles.map { it.profile.id })
        assertNull(cleaned.settings)
        assertEquals("manual", cleaned.activeProfileId)
        assertEquals("node1", cleaned.activeNodeId)
        assertEquals(mapOf("airport" to "n1", "manual" to "n2"), cleaned.profileNodeMemory)
        assertEquals(mapOf("airport" to true, "local" to true), cleaned.profileAutoSelection)
    }

    @Test
    fun `export and import paths are nodes only`() {
        val source = File("src/main/java/com/mubox/app/repository/DataExportRepository.kt").readText()
        assertTrue(source.contains("profiles.value.filter { isBackupProfile(it) }"))
        assertTrue(source.contains("settings = null,"))
        assertTrue(source.contains("Result.success(nodesOnly(exportData))"))
        assertTrue(!source.contains("importSettings(exportData.settings"))
    }
}
