package com.mubox.app.repository

import com.mubox.app.database.entity.ProfileEntity
import com.mubox.app.model.GhProxyMirror
import com.mubox.app.model.ProfileType
import com.mubox.app.model.ProfileUi
import com.mubox.app.model.RuleSet
import com.mubox.app.model.RuleSetType
import com.mubox.app.service.SubscriptionAutoUpdateWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * New-subscription defaults tests (items 3-5): a newly added subscription
 * auto-updates daily and pre-resolves DNS, and rule sets download via the
 * jsDelivr mirror by default.
 *
 * The edit path is intentionally NOT covered by changing these defaults: the
 * edit-path parameter defaults (ProfilesViewModel.updateProfileMetadata and
 * ConfigRepository.updateProfileMetadata, both 0/false) must stay 0/false so
 * editing an existing profile never silently enables auto-update or
 * pre-resolve. Those literals are guarded by the Python mirror-simulation
 * (defaults_sim.py), which asserts them from source — a unit test cannot
 * observe a function parameter default without an instance, and both
 * functions need Android.
 */
class SubscriptionDefaultsTest {

    @Test
    fun newProfileUiDefaultsToDailyUpdateAndPreResolve() {
        val profile = ProfileUi(
            id = "p1",
            name = "sub",
            url = "https://example.com/sub",
            lastUpdated = 0L,
            enabled = true
        )

        assertEquals(1440, profile.autoUpdateInterval)
        assertTrue(profile.dnsPreResolve)
    }

    @Test
    fun newProfileEntityDefaultsToDailyUpdateAndPreResolve() {
        val entity = ProfileEntity(
            id = "p1",
            name = "sub",
            type = ProfileType.Subscription,
            url = "https://example.com/sub",
            lastUpdated = 0L,
            enabled = true
        )

        assertEquals(1440, entity.autoUpdateInterval)
        assertTrue(entity.dnsPreResolve)
    }

    @Test
    fun dailyIntervalSurvivesImportNormalization() {
        // importFromSubscription normalizes the interval before storing it;
        // 1440 must pass through unchanged (minimum is 15).
        assertEquals(1440, SubscriptionAutoUpdateWorker.normalizeIntervalMinutes(1440))
    }

    @Test
    fun explicitZeroIntervalStaysDisabled() {
        // A caller that explicitly passes 0 (e.g. a deep link with
        // interval=0) must still mean "disabled", not the 15-minute minimum.
        assertEquals(0, SubscriptionAutoUpdateWorker.normalizeIntervalMinutes(0))
    }

    @Test
    fun jsDelivrMirrorProducesExactGeositeCnUrl() {
        val rawUrl = "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/geosite-cn.srs"

        val mirrored = RuleSetRepository.normalizeRuleSetUrl(rawUrl, GhProxyMirror.JSDELIVR_CDN.url)

        assertEquals(
            "https://cdn.jsdelivr.net/gh/SagerNet/sing-geosite@rule-set/geosite-cn.srs",
            mirrored
        )
    }

    @Test
    fun originMirrorLeavesRawUrlUnchanged() {
        val rawUrl = "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/geosite-cn.srs"

        assertEquals(
            rawUrl,
            RuleSetRepository.normalizeRuleSetUrl(rawUrl, GhProxyMirror.SAGERNET_ORIGIN.url)
        )
    }

    @Test
    fun mirrorSwitchDoesNotInvalidateDownloadedCache() {
        // The source key canonicalizes to the raw URL, so switching the
        // mirror (e.g. by the new jsDelivr default) must not invalidate an
        // already downloaded .srs file.
        val raw = RuleSet(tag = "geosite-cn", type = RuleSetType.REMOTE, url = "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/geosite-cn.srs")
        val mirrored = raw.copy(url = "https://cdn.jsdelivr.net/gh/SagerNet/sing-geosite@rule-set/geosite-cn.srs")

        assertEquals(RuleSetRepository.ruleSetSourceKey(raw), RuleSetRepository.ruleSetSourceKey(mirrored))
    }
}
