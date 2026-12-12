package com.mubox.app.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ExitIpFetcherTest {

    @Test
    fun retryDelaysAreShortLadder() {
        assertEquals(listOf(800L, 2_000L), ExitIpFetcher.retryDelaysMs())
    }

    @Test
    fun maskExitIpKeepsFirstTwoOctets() {
        assertEquals("86.53.***.**", ExitIpFetcher.maskExitIp("86.53.180.55"))
    }
}
