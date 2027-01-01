package com.smnexstudio.panelglass.core.pipeline

import com.smnexstudio.panelglass.core.model.EngineId
import com.smnexstudio.panelglass.core.model.IntRect
import com.smnexstudio.panelglass.core.model.ReadState
import com.smnexstudio.panelglass.core.model.RegionKind
import com.smnexstudio.panelglass.core.model.TextRegion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** How an image's regions are split into engine calls (issue #37: one long cloud call ran past the watchdog). */
class TranslateGroupsTest {
    private fun region(text: String, state: ReadState = ReadState.READ) =
        TextRegion(bbox = IntRect(0, 0, 10, 10), kind = RegionKind.ENCLOSED, text = text, state = state)

    private fun regions(n: Int, chars: Int = 20) = List(n) { region("a".repeat(chars)) }

    @Test fun aComicScreenIsStillOneCloudCall() {
        assertEquals(listOf((0 until 12).toList()), TranslateGroups.plan(EngineId.CUSTOM, regions(12)))
        assertEquals(1, TranslateGroups.plan(EngineId.GEMINI, regions(TranslateGroups.CLOUD_GROUP)).size)
    }

    @Test fun aWholeComicPageIsOneStructuredCloudCall() {
        // The reference page's 20 blocks stay together so the model sees the whole page in reading order.
        assertEquals(1, TranslateGroups.plan(EngineId.GEMINI, regions(20)).size)
    }

    @Test fun manyRegionsAreSplitByCount() {
        val groups = TranslateGroups.plan(EngineId.CUSTOM, regions(40))
        assertEquals(listOf(32, 8), groups.map { it.size })
        assertEquals((0 until 40).toList(), groups.flatten(), "every region once, in reading order")
    }

    @Test fun longTextIsSplitByCharacters() {
        // Ten comments of 400 characters: 7 fit under 3,000, so two calls.
        val groups = TranslateGroups.plan(EngineId.GEMINI, regions(10, chars = 400))
        assertEquals(listOf(7, 3), groups.map { it.size })
    }

    @Test fun oneRegionLongerThanTheBudgetIsAGroupOfItsOwnAndNeverCut() {
        val rs = listOf(region("a".repeat(30)), region("b".repeat(TranslateGroups.CLOUD_CHARS + 500)), region("c".repeat(30)))
        assertEquals(listOf(listOf(0), listOf(1), listOf(2)), TranslateGroups.plan(EngineId.CUSTOM, rs))
    }

    @Test fun unreadRegionsWeighAsABubble() {
        val rs = List(30) { region("[unread]", ReadState.UNREAD) }
        val groups = TranslateGroups.plan(EngineId.GEMINI, rs)
        assertEquals(listOf(30), groups.map { it.size })
    }

    @Test fun onDeviceModelsKeepGroupsOfFour() {
        assertEquals(listOf(4, 4, 2), TranslateGroups.plan(EngineId.QWEN15_LOCAL, regions(10)).map { it.size })
    }

    @Test fun mlKitIsOneCall() {
        assertEquals(1, TranslateGroups.plan(EngineId.GOOGLE, regions(40, chars = 400)).size)
    }

    @Test fun nothingToTranslateIsNoGroup() {
        assertTrue(TranslateGroups.plan(EngineId.CUSTOM, emptyList()).isEmpty())
    }
}
