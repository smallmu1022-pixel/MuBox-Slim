package com.mubox.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PerAppVpnPolicyTest {
    private val apps = listOf(
        InstalledAppUi("com.one", "One", false, true, uid = 10001),
        InstalledAppUi("com.shared.a", "Shared A", false, true, uid = 10002),
        InstalledAppUi("com.shared.b", "Shared B", false, false, uid = 10002),
        InstalledAppUi("com.three", "Three", false, true, uid = 10003)
    )

    @Test
    fun storedAllModeAutoJudgesAsBlocklistCapturingUnchecked() {
        val scope = PerAppVpnScopeResolver.resolve(
            PerAppVpnPolicy.from(AppSettings(vpnAppMode = VpnAppMode.ALL)),
            apps,
            "com.one"
        )

        assertEquals(setOf("com.shared.a", "com.shared.b", "com.three"), scope.capturedPackages)
        assertEquals(setOf("com.one"), scope.builderDisallowedPackages)
    }

    @Test
    fun storedAllowlistAutoJudgesAsBlocklistPreservingDirectList() {
        val settings = AppSettings(
            vpnAppMode = VpnAppMode.ALLOWLIST,
            vpnAllowlist = "com.one",
            vpnBlocklist = "com.shared.a"
        )

        val scope = PerAppVpnScopeResolver.resolve(PerAppVpnPolicy.from(settings), apps, "com.mubox.app")

        // 自动判定：勾直连(com.shared.a 及同 UID)排除，未勾代理
        assertEquals(setOf("com.one", "com.three"), scope.capturedPackages)
        assertEquals(setOf("com.shared.a", "com.mubox.app"), scope.builderDisallowedPackages)
    }

    @Test
    fun blocklistExcludesEveryPackageSharingSelectedUid() {
        val settings = AppSettings(
            vpnAppMode = VpnAppMode.BLOCKLIST,
            vpnBlocklist = "com.shared.a"
        )

        val scope = PerAppVpnScopeResolver.resolve(PerAppVpnPolicy.from(settings), apps, "com.mubox.app")

        assertFalse("com.shared.a" in scope.capturedPackages)
        assertFalse("com.shared.b" in scope.capturedPackages)
        assertTrue("com.one" in scope.capturedPackages)
    }

    @Test
    fun digestIsOrderIndependentAndChangesWithDirectList() {
        val first = PerAppVpnPolicy.from(
            AppSettings(vpnAppMode = VpnAppMode.ALL, vpnBlocklist = "com.b\ncom.a")
        )
        val reordered = PerAppVpnPolicy.from(
            AppSettings(vpnAppMode = VpnAppMode.ALLOWLIST, vpnBlocklist = "com.a\ncom.b")
        )
        val differentMode = PerAppVpnPolicy.from(
            AppSettings(vpnAppMode = VpnAppMode.BLOCKLIST, vpnBlocklist = "com.a\ncom.c")
        )

        assertEquals(first.digest(), reordered.digest())
        assertNotEquals(first.digest(), differentMode.digest())
    }

    @Test
    fun storedModeDoesNotChangeAppliedDigest() {
        val first = PerAppVpnPolicy.from(
            AppSettings(
                vpnAppMode = VpnAppMode.ALL,
                vpnBlocklist = "com.direct"
            )
        )
        val changedDraft = PerAppVpnPolicy.from(
            AppSettings(
                vpnAppMode = VpnAppMode.BLOCKLIST,
                vpnBlocklist = "com.direct"
            )
        )

        assertEquals(first.digest(), changedDraft.digest())
    }

    @Test
    fun normalizedForcesGlobalBlocklistPreservingDirectList() {
        val migrated = AppSettings(
            vpnRouteMode = VpnRouteMode.CUSTOM,
            vpnRouteIncludeCidrs = "10.0.0.0/8",
            vpnAppMode = VpnAppMode.ALL,
            vpnBlocklist = "com.direct"
        ).normalized()
        assertEquals(VpnRouteMode.GLOBAL, migrated.vpnRouteMode)
        assertEquals(VpnAppMode.BLOCKLIST, migrated.vpnAppMode)
        assertEquals("com.direct", migrated.vpnBlocklist)
    }

    @Test
    fun revisionSaturatesAtLongMaxValue() {
        assertEquals(1L, PerAppVpnPolicy.nextRevision(0L))
        assertEquals(Long.MAX_VALUE, PerAppVpnPolicy.nextRevision(Long.MAX_VALUE))
    }
}
