package com.mubox.app.repository

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.mubox.app.model.AppSettings
import com.mubox.app.repository.store.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L2 remote-DNS fallback settings tests: the version-gated migration that
 * recovers the intended defaults for pre-L2 records (plain Gson does not
 * apply Kotlin defaults to missing keys), and the backup-import
 * normalization, which has no stored version to consult.
 */
class SettingsRemoteDnsFallbackTest {

    /** Simulates a pre-L2 stored record: every field except the three new ones. */
    private fun preL2Record(): AppSettings {
        val jsonObject = JsonParser.parseString(Gson().toJson(AppSettings())).asJsonObject
        jsonObject.remove("remoteDnsFallbackEnabled")
        jsonObject.remove("remoteDnsFallbackUrl")
        jsonObject.remove("dnsQueryTimeoutSec")
        return Gson().fromJson(jsonObject, AppSettings::class.java)
    }

    @Test
    fun migrateV14AppliesL2Defaults() {
        val migrated = SettingsStore.migrateSettings(14, preL2Record())

        assertTrue(migrated.remoteDnsFallbackEnabled)
        assertEquals(AppSettings.DEFAULT_REMOTE_DNS_FALLBACK, migrated.remoteDnsFallbackUrl)
        assertEquals(10, migrated.dnsQueryTimeoutSec)
    }

    @Test
    fun migrateV14NormalizesOutOfRangeTimeout() {
        val timeout99 = SettingsStore.migrateSettings(14, AppSettings().copy(dnsQueryTimeoutSec = 99))
        val timeout1 = SettingsStore.migrateSettings(14, AppSettings().copy(dnsQueryTimeoutSec = 1))
        val timeout0 = SettingsStore.migrateSettings(14, AppSettings().copy(dnsQueryTimeoutSec = 0))

        assertEquals(10, timeout99.dnsQueryTimeoutSec)
        assertEquals(3, timeout1.dnsQueryTimeoutSec)
        // Gson reads a missing stored timeout as 0: it maps to the 10s default,
        // not the 3s minimum.
        assertEquals(10, timeout0.dnsQueryTimeoutSec)
    }

    @Test
    fun migrateV14RecoversBlankFallbackUrl() {
        val migrated = SettingsStore.migrateSettings(14, AppSettings().copy(remoteDnsFallbackUrl = "   "))

        assertEquals(AppSettings.DEFAULT_REMOTE_DNS_FALLBACK, migrated.remoteDnsFallbackUrl)
    }

    @Test
    fun migrateV15RespectsStoredValues() {
        val stored = AppSettings().copy(
            remoteDnsFallbackEnabled = false,
            remoteDnsFallbackUrl = "https://9.9.9.9/dns-query",
            dnsQueryTimeoutSec = 7
        )
        val migrated = SettingsStore.migrateSettings(15, stored)

        assertFalse(migrated.remoteDnsFallbackEnabled)
        assertEquals("https://9.9.9.9/dns-query", migrated.remoteDnsFallbackUrl)
        assertEquals(7, migrated.dnsQueryTimeoutSec)
    }

    @Test
    fun importNormalizesBlankUrlAndZeroTimeout() {
        val imported = AppSettings().copy(remoteDnsFallbackUrl = "", dnsQueryTimeoutSec = 0)
        val result = SettingsRepository.buildImportedSettings(AppSettings(), imported, importRules = false)

        assertEquals(AppSettings.DEFAULT_REMOTE_DNS_FALLBACK, result.remoteDnsFallbackUrl)
        assertEquals(10, result.dnsQueryTimeoutSec)
    }

    @Test
    fun importClampsOutOfRangeTimeout() {
        val imported = AppSettings().copy(dnsQueryTimeoutSec = 99)
        val result = SettingsRepository.buildImportedSettings(AppSettings(), imported, importRules = false)

        assertEquals(10, result.dnsQueryTimeoutSec)
    }

    @Test
    fun importKeepsExplicitlyDisabledFallback() {
        // Documented decision: without a stored version, a missing field and
        // an explicit false are indistinguishable, so import must not force
        // the default true — that would override a user's explicit opt-out.
        val imported = AppSettings().copy(remoteDnsFallbackEnabled = false)
        val result = SettingsRepository.buildImportedSettings(AppSettings(), imported, importRules = false)

        assertFalse(result.remoteDnsFallbackEnabled)
    }
}

