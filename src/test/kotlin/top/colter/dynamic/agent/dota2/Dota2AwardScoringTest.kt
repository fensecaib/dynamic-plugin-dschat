package top.colter.dynamic.agent.dota2

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class Dota2AwardScoringTest {
    @Test fun `sustained team contribution can outweigh raw farm and damage`() {
        val team = listOf(
            player(0, 15, 4, 5, 700, 350, 45_000, 4500, 0),
            player(1, 4, 6, 23, 500, 180, 19_000, 3500, 20_000),
            player(2, 1, 15, 4, 250, 60, 5000, 0, 0),
        )
        val match = match(team)
        val scores = Dota2AwardMethod.entries.associateWith {
            assertNotNull(evaluateDota2Awards(match, team.withIndex().toList(), it))
        }
        assertEquals(0, scores.getValue(Dota2AwardMethod.ECONOMY).standoutIndex)
        val selected = scores.getValue(Dota2AwardMethod.SUSTAIN)
        assertEquals(1, selected.standoutIndex)
        assertEquals(2, selected.criminalIndex)
    }

    @Test fun `partial stat columns are skipped and ties use slots regardless of row order`() {
        val earlierSlot = player(0, 2, 3, 8, 400, 60, 8000, null, 0)
        val laterSlot = player(2, 2, 3, 8, 400, 60, 8000, 10_000, 0)
        val team = listOf(laterSlot, earlierSlot)
        val selected = assertNotNull(evaluateDota2Awards(match(team), team.withIndex().toList()))
        assertEquals(1, selected.standoutIndex)
        assertEquals(0, selected.criminalIndex)
        assertEquals(0.0, selected.standoutMargin)
        val missing = listOf(buildJsonObject { put("player_slot", 0) })
        assertNull(evaluateDota2Awards(match(missing), missing.withIndex().toList()))
    }

    @Test fun `healing bonus remains capped after normalizing missing benchmark columns`() {
        val team = listOf(
            player(0, 2, 3, 4, 500, 100, 10000, 5000, 0),
            player(1, 2, 3, 4, 500, 100, 10000, 5000, 1_000_000),
        )
        val selected = assertNotNull(evaluateDota2Awards(match(team), team.withIndex().toList()))
        assertEquals(1, selected.standoutIndex)
        assertEquals(0.20, assertNotNull(selected.standoutMargin), 1e-9)
    }

    @Test fun `healing without participation earns half of the contextual bonus`() {
        val team = listOf(
            player(0, 0, 3, 0, 400, 100, 10000, 0, 0),
            player(1, 0, 3, 0, 400, 100, 10000, 0, 10_000),
        )
        val selected = assertNotNull(evaluateDota2Awards(match(team), team.withIndex().toList()))
        val healingPerMinute = 250.0
        val fullContextualBonus = 0.30 * healingPerMinute / (healingPerMinute + 75) * 0.55 / 0.93
        assertEquals(1, selected.standoutIndex)
        assertEquals(0.5 * fullContextualBonus, assertNotNull(selected.standoutMargin), 1e-9)
    }

    @Test fun `participation contributes to a close criminal ranking without changing the standout`() {
        val team = listOf(
            player(0, 2, 5, 20, 371, 110, 7381, 283, 20_015),
            player(1, 7, 3, 14, 591, 479, 22_935, 1925, 0),
            player(2, 7, 3, 12, 664, 577, 16_885, 3740, 400),
            player(3, 6, 3, 15, 425, 206, 12_666, 1645, 4),
            player(4, 10, 1, 14, 676, 497, 33_882, 9669, 0),
        )
        val selected = assertNotNull(evaluateDota2Awards(match(team, 3155), team.withIndex().toList()))
        assertEquals(4, selected.standoutIndex)
        assertEquals(3, selected.criminalIndex)
    }

    private fun match(team: List<JsonObject>, duration: Int = 2400) = buildJsonObject {
        put("duration", duration)
        putJsonArray("players") { team.forEach { add(it) } }
    }

    private fun player(slot: Int, kills: Int, deaths: Int, assists: Int, gpm: Int, cs: Int, damage: Int, tower: Int?, healing: Int) =
        buildJsonObject {
            put("player_slot", slot)
            put("kills", kills)
            put("deaths", deaths)
            put("assists", assists)
            put("gold_per_min", gpm)
            put("last_hits", cs)
            put("hero_damage", damage)
            tower?.let { put("tower_damage", it) }
            put("hero_healing", healing)
        }
}
