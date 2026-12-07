package com.mubox.app.repository

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.mubox.app.model.AppSettings
import com.mubox.app.model.RuleSet
import com.mubox.app.model.RuleSetOutboundMode
import com.mubox.app.model.RuleSetType
import com.mubox.app.repository.store.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Default rule set bootstrap tests (v16): the five defaults are enabled, the
 * version-gated migration claims pre-v16 rows so the bootstrap never touches
 * existing users, and the pure bootstrap decision helpers behave.
 *
 * The bootstrap flow itself (download -> enable -> mark, with prefetch
 * results driving the branches) needs Android — SettingsRepository takes a
 * Context, RuleSetRepository touches files and the network — so those
 * branches are covered by the Python mirror-simulation instead
 * (bootstrap_sim.py): marker full -> no-op; empty list -> seed + enable on
 * prefetch success; prefetch failure -> stays disabled, tag not marked;
 * manually-disabled tag already in the set -> never re-enabled; old-user
 * claim -> list untouched.
 */
class DefaultRuleSetsBootstrapTest {

    private val expectedTags = setOf(
        "geosite-cn",
        "geoip-cn",
        "geosite-geolocation-!cn",
        "geosite-category-ads-all",
        "geosite-private"
    )

    private fun seedEntry(tag: String, enabled: Boolean): RuleSet = RuleSet(
        tag = tag,
        type = RuleSetType.REMOTE,
        url = "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/$tag.srs",
        enabled = enabled,
        outboundMode = RuleSetOutboundMode.DIRECT
    )

    /** Simulates a pre-v16 stored record: the marker field is absent. */
    private fun preV16Record(): AppSettings {
        val jsonObject = JsonParser.parseString(Gson().toJson(AppSettings())).asJsonObject
        jsonObject.remove("defaultRuleSetsBootstrappedTags")
        return Gson().fromJson(jsonObject, AppSettings::class.java)
    }

    @Test
    fun defaultRuleSetsAreAllEnabled() {
        val defaults = SettingsRepository.buildDefaultRuleSets()

        assertEquals(expectedTags, defaults.map { it.tag }.toSet())
        assertTrue(defaults.all { it.enabled })
        assertTrue(defaults.all { it.type == RuleSetType.REMOTE })
        assertEquals(RuleSetOutboundMode.DIRECT, defaults.first { it.tag == "geosite-cn" }.outboundMode)
        assertEquals(RuleSetOutboundMode.DIRECT, defaults.first { it.tag == "geoip-cn" }.outboundMode)
        assertEquals(RuleSetOutboundMode.PROXY, defaults.first { it.tag == "geosite-geolocation-!cn" }.outboundMode)
        assertEquals(RuleSetOutboundMode.BLOCK, defaults.first { it.tag == "geosite-category-ads-all" }.outboundMode)
        assertEquals(RuleSetOutboundMode.DIRECT, defaults.first { it.tag == "geosite-private" }.outboundMode)
    }

    @Test
    fun migrateV15ClaimsAllFiveTags() {
        val migrated = SettingsStore.migrateSettings(15, preV16Record())

        assertEquals(expectedTags, migrated.defaultRuleSetsBootstrappedTags)
    }

    @Test
    fun migrateV15ClaimsOldUserWithoutTouchingRuleSets() {
        // An existing user may already have enabled a rule set by hand; the
        // migration must only fill the marker, never flip any entry.
        val stored = preV16Record().copy(
            ruleSets = listOf(
                seedEntry("geosite-cn", enabled = true),
                seedEntry("geoip-cn", enabled = false)
            )
        )
        val migrated = SettingsStore.migrateSettings(15, stored)

        assertEquals(expectedTags, migrated.defaultRuleSetsBootstrappedTags)
        assertEquals(stored.ruleSets, migrated.ruleSets)
    }

    @Test
    fun migrateV15OverwritesPartialMarker() {
        // A v15 row cannot legitimately carry a partial marker (the field did
        // not exist yet); claiming all five is the safe old-user behavior.
        val stored = preV16Record().copy(
            defaultRuleSetsBootstrappedTags = setOf("geosite-cn")
        )
        val migrated = SettingsStore.migrateSettings(15, stored)

        assertEquals(expectedTags, migrated.defaultRuleSetsBootstrappedTags)
    }

    @Test
    fun migrateV16KeepsEmptyMarkerForNewInstalls() {
        // New installs have no stored row; a v16 record with an empty marker
        // must stay empty so the bootstrap runs for it.
        val migrated = SettingsStore.migrateSettings(16, preV16Record())

        assertEquals(emptySet<String>(), migrated.defaultRuleSetsBootstrappedTags)
    }

    @Test
    fun migrateV16LeavesPartialMarkerUntouched() {
        // A partially bootstrapped new install retries only the missing tags
        // next startup; the migration must not claim the rest.
        val stored = AppSettings().copy(
            defaultRuleSetsBootstrappedTags = setOf("geosite-cn", "geoip-cn")
        )
        val migrated = SettingsStore.migrateSettings(16, stored)

        assertEquals(setOf("geosite-cn", "geoip-cn"), migrated.defaultRuleSetsBootstrappedTags)
    }

    @Test
    fun migrateV16LeavesFullMarkerUntouched() {
        val stored = AppSettings().copy(defaultRuleSetsBootstrappedTags = expectedTags)
        val migrated = SettingsStore.migrateSettings(16, stored)

        assertEquals(expectedTags, migrated.defaultRuleSetsBootstrappedTags)
    }

    @Test
    fun isPureSeedStateDetectsUntouchedSeeds() {
        val seeds = expectedTags.map { seedEntry(it, enabled = false) }

        assertTrue(SettingsRepository.isPureSeedState(seeds) { false })
    }

    @Test
    fun isPureSeedStateRejectsEmptyList() {
        assertFalse(SettingsRepository.isPureSeedState(emptyList()) { false })
    }

    @Test
    fun isPureSeedStateRejectsAnyEnabledEntry() {
        val seeds = expectedTags.map { seedEntry(it, enabled = false) } +
            seedEntry("geosite-cn", enabled = true)

        assertFalse(SettingsRepository.isPureSeedState(seeds) { false })
    }

    @Test
    fun isPureSeedStateRejectsAnyVerifiedFile() {
        val seeds = expectedTags.map { seedEntry(it, enabled = false) }

        assertFalse(SettingsRepository.isPureSeedState(seeds) { it.tag == "geoip-cn" })
    }

    @Test
    fun isSameRuleSetSourceIgnoresIdAndEnabled() {
        val a = seedEntry("geosite-cn", enabled = false)
        // A fresh getDefaultRuleSets() call mints a different random id, and
        // the stored seed is disabled while the default says enabled.
        val b = seedEntry("geosite-cn", enabled = true)

        assertTrue(a.id != b.id)
        assertTrue(SettingsRepository.isSameRuleSetSource(a, b))
    }

    @Test
    fun isSameRuleSetSourceRejectsChangedUrl() {
        val a = seedEntry("geosite-cn", enabled = false)
        val edited = a.copy(url = "https://example.com/other.srs")

        assertFalse(SettingsRepository.isSameRuleSetSource(a, edited))
    }

    @Test
    fun isSameRuleSetSourceRejectsChangedOutbound() {
        val a = seedEntry("geosite-cn", enabled = false)
        val edited = a.copy(outboundMode = RuleSetOutboundMode.PROXY)

        assertFalse(SettingsRepository.isSameRuleSetSource(a, edited))
    }
}
