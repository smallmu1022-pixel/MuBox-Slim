package com.mubox.app.service.manager

import org.junit.Assert.assertEquals
import org.junit.Test

class ChainLabelResolutionTest {

    private val displayNames = mapOf(
        "hk-airport" to "香港机场",
        "jp-airport" to "日本机场"
    )

    private fun resolve(
        exitTag: String?,
        detourByExitTag: Map<String, String>,
        groupTags: Set<String> = emptySet(),
        groupSelections: Map<String, String> = emptyMap()
    ): String = CommandManager.resolveChainLabel(
        exitTag = exitTag,
        detourByExitTag = detourByExitTag,
        groupTags = groupTags,
        groupSelections = groupSelections,
        resolveDisplayName = { tag -> displayNames[tag] }
    )

    @Test
    fun singleSelectDetourResolvesFrontDisplayName() {
        val label = resolve(
            exitTag = "uk-exit",
            detourByExitTag = mapOf("uk-exit" to "hk-airport")
        )

        assertEquals("香港机场", label)
    }

    @Test
    fun multiSelectDetourGroupUsesCurrentGroupSelection() {
        val label = resolve(
            exitTag = "uk-exit",
            detourByExitTag = mapOf("uk-exit" to "detour-auto-uk-exit"),
            groupTags = setOf("detour-auto-uk-exit"),
            groupSelections = mapOf("detour-auto-uk-exit" to "jp-airport")
        )

        assertEquals("日本机场", label)
    }

    @Test
    fun noDetourReturnsEmpty() {
        val label = resolve(
            exitTag = "uk-exit",
            detourByExitTag = mapOf("other-exit" to "hk-airport")
        )

        assertEquals("", label)
        assertEquals("", resolve(exitTag = null, detourByExitTag = emptyMap()))
    }

    @Test
    fun detourGroupNotPushedYetReturnsEmpty() {
        val label = resolve(
            exitTag = "uk-exit",
            detourByExitTag = mapOf("uk-exit" to "detour-auto-uk-exit"),
            groupTags = setOf("detour-auto-uk-exit"),
            groupSelections = emptyMap()
        )

        assertEquals("", label)
    }

    @Test
    fun unresolvedDisplayNameFallsBackToStrippedRuntimeTag() {
        val label = resolve(
            exitTag = "uk-exit",
            detourByExitTag = mapOf("uk-exit" to "hk-airport#abcd1234")
        )

        assertEquals("hk-airport", label)
        assertEquals("plain", CommandManager.stripRuntimeTagSuffix("plain"))
        assertEquals("a#b c", CommandManager.stripRuntimeTagSuffix("a#b c"))
    }
}
