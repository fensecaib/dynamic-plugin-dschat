package top.colter.dynamic.agent.dota2

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

internal enum class Dota2AwardMethod(val label: String) {
    ECONOMY("传统核心"),
    COMBAT("团战输出"),
    OBJECTIVES("目标推进"),
    HERO_BENCHMARK("同英雄基准"),
    EFFICIENCY("资源效率"),
    BALANCED("综合贡献"),
    SUSTAIN("推进与续航"),
}

internal data class Dota2TeamAwards(
    val standoutIndex: Int,
    val criminalIndex: Int?,
    val standoutMargin: Double?,
)

private enum class Feature {
    GPM, LAST_HITS, TOWER, TEAM_TOWER, KILLS, ASSISTS, SURVIVAL, KDA, PARTICIPATION,
    DAMAGE, BENCHMARK, EFFICIENCY, HEALING, SUSTAIN,
}

private val awardWeights = mapOf(
    Dota2AwardMethod.ECONOMY to mapOf(
        Feature.GPM to .25, Feature.LAST_HITS to .20, Feature.TEAM_TOWER to .20,
        Feature.KILLS to .15, Feature.SURVIVAL to .15, Feature.KDA to .05,
    ),
    Dota2AwardMethod.COMBAT to mapOf(
        Feature.PARTICIPATION to .35, Feature.DAMAGE to .30, Feature.KILLS to .15,
        Feature.ASSISTS to .08, Feature.SURVIVAL to .12,
    ),
    Dota2AwardMethod.OBJECTIVES to mapOf(
        Feature.TOWER to .53, Feature.PARTICIPATION to .15, Feature.GPM to .15, Feature.SURVIVAL to .17,
    ),
    Dota2AwardMethod.HERO_BENCHMARK to mapOf(
        Feature.BENCHMARK to .70, Feature.PARTICIPATION to .20, Feature.TOWER to .10,
    ),
    Dota2AwardMethod.EFFICIENCY to mapOf(
        Feature.EFFICIENCY to .58, Feature.TOWER to .18, Feature.PARTICIPATION to .14, Feature.SURVIVAL to .10,
    ),
    Dota2AwardMethod.BALANCED to mapOf(
        Feature.TOWER to .31, Feature.GPM to .14, Feature.LAST_HITS to .07, Feature.PARTICIPATION to .09,
        Feature.DAMAGE to .07, Feature.SURVIVAL to .09, Feature.BENCHMARK to .08, Feature.HEALING to .15,
    ),
    Dota2AwardMethod.SUSTAIN to mapOf(
        Feature.TOWER to .24, Feature.GPM to .105, Feature.LAST_HITS to .055, Feature.PARTICIPATION to .10,
        Feature.DAMAGE to .055, Feature.SURVIVAL to .075, Feature.BENCHMARK to .07, Feature.SUSTAIN to .30,
    ),
)

private val heroBenchmarkFields = listOf(
    "gold_per_min", "kills_per_min", "deaths_per_min", "assists_per_min", "hero_damage_per_min",
    "tower_damage", "last_hits_per_min", "denies_per_min",
)

private data class AwardRank(val row: Int, val slot: Int, val score: Double, val criminalScore: Double)

internal fun evaluateDota2Awards(
    match: JsonObject,
    players: List<IndexedValue<JsonObject>>,
    method: Dota2AwardMethod = Dota2AwardMethod.SUSTAIN,
): Dota2TeamAwards? {
    if (players.isEmpty()) return null
    val weights = awardWeights.getValue(method)
    val features = awardFeatures(match, players.map { it.value }, weights.keys)
    val present = weights.mapNotNull { (feature, weight) ->
        features[feature]?.let { it to weight }
    }
    if (present.isEmpty()) return null

    val totalWeight = present.sumOf { it.second }
    val survival = features[Feature.SURVIVAL]
    val participation = features[Feature.PARTICIPATION]
    val sustainWeight = weights[Feature.SUSTAIN]
    val sustain = features[Feature.SUSTAIN]
    val ranks = players.mapIndexed { position, (row, player) ->
        val weightedScore = present.sumOf { (values, weight) -> values[position] * weight } / totalWeight
        val score = if (sustainWeight != null && sustain != null) {
            val healing = sustain[position] * sustainWeight / totalWeight
            val engagement = participation?.let { (0.50 + it[position]).coerceAtMost(1.0) } ?: 1.0
            // Cap the normalized contribution so missing columns cannot raise the treatment ceiling.
            weightedScore - healing + minOf(0.20, healing * engagement)
        } else weightedScore
        val criminalScore = when {
            survival == null -> score
            participation == null -> .75 * score + .25 * survival[position]
            else -> .75 * score + .22 * survival[position] + .03 * participation[position]
        }
        val slot = (player["player_slot"] as? JsonPrimitive)?.intOrNull ?: Int.MAX_VALUE
        AwardRank(row, slot, score, criminalScore)
    }.sortedWith(compareByDescending<AwardRank> { it.score }.thenBy { it.slot }.thenBy { it.row })

    val standout = ranks.first()
    val criminal = ranks.drop(1).minWithOrNull(
        compareBy<AwardRank> { it.criminalScore }.thenBy { it.slot }.thenBy { it.row },
    )
    return Dota2TeamAwards(standout.row, criminal?.row, ranks.getOrNull(1)?.let { standout.score - it.score })
}

private fun awardFeatures(
    match: JsonObject, players: List<JsonObject>, selected: Set<Feature>,
): Map<Feature, List<Double>?> {
    val kills = players.statColumn("kills")
    val assists = players.statColumn("assists")
    val deaths = players.statColumn("deaths")
    val damage = players.statColumn("hero_damage")?.relativeToMaximum()
    val towerDamage = players.statColumn("tower_damage")
    val matchTowerMax = (match["players"] as? JsonArray)?.let { rows ->
        rows.filterIsInstance<JsonObject>().takeIf { it.size == rows.size }?.statColumn("tower_damage")?.maxOrNull()
    }
    val usesHealing = Feature.SUSTAIN in selected || Feature.HEALING in selected || Feature.EFFICIENCY in selected
    val healingRate = if (usesHealing) {
        val minutes = match.stat("duration")?.let { (it / 60).coerceAtLeast(1.0) }
        minutes?.let { duration -> players.statColumn("hero_healing")?.map { it / duration } }
    } else null
    val healing = if (Feature.HEALING in selected || Feature.EFFICIENCY in selected) {
        healingRate?.map { it / (it + 150) }
    } else null

    val tower = if (towerDamage != null && matchTowerMax != null) towerDamage.relativeToMaximum(matchTowerMax) else null
    val survival = deaths?.let { values ->
        val divisor = 1 + values.max()
        values.map { 1 - it / divisor }
    }
    val participation = if (kills != null && assists != null) {
        val divisor = kills.sum().coerceAtLeast(1.0)
        players.indices.map { ((kills[it] + assists[it]) / divisor).coerceAtMost(1.0) }
    } else null
    val kda = if (Feature.KDA in selected && kills != null && assists != null && deaths != null) {
        players.indices.map { (kills[it] + assists[it]) / (deaths[it] + 1) }.relativeToMaximum()
    } else null

    val sustain = if (Feature.SUSTAIN in selected && healingRate != null) {
        val signals = listOfNotNull(tower, participation?.map { it / 2 })
        if (signals.isEmpty()) null else healingRate.mapIndexed { index, rate ->
            rate / (rate + 75) * (.55 + .45 * signals.maxOf { it[index] })
        }
    } else null
    val efficiency = if (Feature.EFFICIENCY in selected) {
        val worth = players.statColumn("net_worth")
        val meanWorth = worth?.average()
        val signals = listOfNotNull(
            participation?.let { it to .42 }, damage?.let { it to .25 }, tower?.let { it to .20 }, healing?.let { it to .13 },
        )
        if (worth == null || meanWorth == null || meanWorth <= 0 || signals.isEmpty()) null
        else worth.mapIndexed { index, netWorth ->
            signals.sumOf { (values, weight) -> values[index] * weight } / (netWorth / meanWorth).coerceAtLeast(.50)
        }.relativeToMaximum()
    } else null

    return mapOf(
        Feature.GPM to if (Feature.GPM in selected) players.statColumn("gold_per_min")?.relativeToMaximum() else null,
        Feature.LAST_HITS to if (Feature.LAST_HITS in selected) players.statColumn("last_hits")?.relativeToMaximum() else null,
        Feature.TOWER to tower,
        Feature.TEAM_TOWER to if (Feature.TEAM_TOWER in selected) towerDamage?.relativeToMaximum() else null,
        Feature.KILLS to if (Feature.KILLS in selected) kills?.relativeToMaximum() else null,
        Feature.ASSISTS to if (Feature.ASSISTS in selected) assists?.relativeToMaximum() else null,
        Feature.SURVIVAL to survival,
        Feature.KDA to kda,
        Feature.PARTICIPATION to participation,
        Feature.DAMAGE to damage,
        Feature.BENCHMARK to if (Feature.BENCHMARK in selected) heroBenchmarks(players) else null,
        Feature.EFFICIENCY to efficiency,
        Feature.HEALING to healing,
        Feature.SUSTAIN to sustain,
    )
}

private fun heroBenchmarks(players: List<JsonObject>): List<Double>? {
    val profiles = players.map { it["benchmarks"] as? JsonObject ?: return null }
    val columns = heroBenchmarkFields.mapNotNull { field ->
        profiles.map { profile ->
            val metric = profile[field] as? JsonObject ?: return@mapNotNull null
            val raw = metric.stat("raw") ?: return@mapNotNull null
            val percentile = metric.stat("pct")?.takeIf { it <= 1 } ?: return@mapNotNull null
            if (raw > 0 || field == "deaths_per_min") percentile else 0.0
        }
    }
    if (columns.isEmpty()) return null
    return players.indices.map { index -> columns.sumOf { it[index] } / columns.size }
}

// A missing value removes that metric for every teammate, preserving comparable scores.
private fun List<JsonObject>.statColumn(key: String): List<Double>? = map { it.stat(key) ?: return null }

private fun JsonObject.stat(key: String): Double? =
    (this[key] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it >= 0.0 }

private fun List<Double>.relativeToMaximum(maximum: Double = max()): List<Double> =
    map { if (maximum > 0) it / maximum else 0.0 }
