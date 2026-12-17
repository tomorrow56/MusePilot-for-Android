package gg.neighbor.musedive

import gg.neighbor.musedive.core.PilotPlan
import gg.neighbor.musedive.core.PlanText
import gg.neighbor.musedive.core.ScreenElement
import gg.neighbor.musedive.core.ScreenTextMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PilotPlanTest {

    @Test
    fun parsesMultilineAndOneLinePlans() {
        val text = """
            ```
            ADVPILOT 1
            1. OPEN Settings | 設定
            2. TAP "Battery" | バッテリー
            3. SCROLL DOWN
            4. WAIT 0.5
            5. TYPE "hello"
            6. ENTER
            7. SEE Low Power Mode | 低電力モード
            END
            ```
        """.trimIndent()

        val plan = PlanText.parse(text)
        assertEquals(7, plan.steps.size)
        assertEquals(PilotPlan.Step.Open(listOf("Settings", "設定")), plan.steps[0])
        assertEquals(PilotPlan.Step.Tap(listOf("Battery", "バッテリー")), plan.steps[1])
        assertEquals(PilotPlan.Step.Scroll(PilotPlan.Direction.DOWN), plan.steps[2])
        assertEquals(PilotPlan.Step.Wait(0.5), plan.steps[3])
        assertEquals(PilotPlan.Step.Type("hello"), plan.steps[4])
        assertEquals(PilotPlan.Step.Enter, plan.steps[5])
        assertEquals(PilotPlan.Step.See(listOf("Low Power Mode", "低電力モード")), plan.steps[6])

        val oneLine = PlanText.oneLine(plan)
        assertEquals(plan, PlanText.parse(oneLine))
    }

    @Test
    fun rejectsMalformedPlans() {
        fun reasonOf(text: String): PlanText.Reason? = try {
            PlanText.parse(text)
            null
        } catch (e: PlanText.ParseException) {
            e.reason
        }

        assertEquals(PlanText.Reason.EMPTY, reasonOf(""))
        assertEquals(PlanText.Reason.MISSING_HEADER, reasonOf("OPEN Settings\nEND"))
        assertEquals(PlanText.Reason.UNSUPPORTED_VERSION, reasonOf("ADVPILOT 2\nHOME\nEND"))
        assertEquals(PlanText.Reason.MISSING_END, reasonOf("ADVPILOT 1\nHOME"))
        assertEquals(PlanText.Reason.BAD_NUMBER, reasonOf("ADVPILOT 1\nWAIT 99\nEND"))
        assertEquals(PlanText.Reason.UNKNOWN_VERB, reasonOf("ADVPILOT 1\nJUMP\nEND"))
    }

    @Test
    fun screenTextMatcherPrefersExactOverSubstring() {
        val elems = listOf(
            ScreenElement("Battery usage", 100.0, 200.0, 80.0, 20.0),
            ScreenElement("Battery", 100.0, 300.0, 60.0, 20.0),
        )
        val matches = ScreenTextMatcher.findMatches(elems, "battery")
        assertEquals(1, matches.size)
        assertEquals(300.0, matches[0].y, 0.01)

        val partial = ScreenTextMatcher.findMatches(elems, "usage")
        assertEquals(1, partial.size)
        assertEquals("Battery usage", partial[0].text)

        assertNotNull(ScreenTextMatcher.findAny(elems, listOf("バッテリー", "Battery")))
        assertNull(ScreenTextMatcher.findAny(elems, listOf("Bluetooth")))
    }
}
