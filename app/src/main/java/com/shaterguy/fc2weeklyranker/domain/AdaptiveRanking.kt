package com.shaterguy.fc2weeklyranker.domain

import com.shaterguy.fc2weeklyranker.data.PostEntity
import com.shaterguy.fc2weeklyranker.data.RankObservationEntity
import java.time.Instant
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.max

private const val HOUR_MILLIS = 3_600_000L
private const val DAY_MILLIS = 86_400_000L
private const val HISTORY_DAYS = 90L
private const val CLOCK_SKEW_MILLIS = 5 * 60_000L
private const val MIN_GROWTH_INTERVAL_MILLIS = 30L * 60L * 1_000L
private const val MAX_GROWTH_INTERVAL_MILLIS = 30L * DAY_MILLIS
private const val MIN_TREND_INTERVAL_HOURS = 0.5
private const val MAX_TREND_INTERVAL_HOURS = 72.0
private const val TREND_LOOKBACK_MILLIS = 72L * HOUR_MILLIS
private const val LN_2 = 0.6931471805599453
private const val MAX_LOG_AGE_CORRECTION = 1.3862943611198906

enum class RankingMode { POPULARITY, TRENDING, RECOMMENDATIONS }

data class RankedPost(
    val post: PostEntity,
    val commentCount: Int?,
    val popularityScore: Double,
    val trendingScore: Double,
    val popularityConfidence: Double,
    val trendingObserved: Boolean,
)

object AdaptiveRanking {
    fun rank(
        posts: List<PostEntity>,
        observations: List<RankObservationEntity>,
        mode: RankingMode,
        nowEpochMillis: Long = System.currentTimeMillis(),
        anchorEpochMillis: Long = nowEpochMillis,
    ): List<RankedPost> {
        if (mode == RankingMode.RECOMMENDATIONS) {
            val (known, unknown) = posts.partition { it.tagRecommendationCount != null }
            val originals = known.associateBy { it.id }
            val scoredPosts = known.map { post ->
                val count = requireNotNull(post.tagRecommendationCount)
                post.copy(
                    recommendationCount = count,
                    dailyRate = dailyRate(Instant.ofEpochMilli(anchorEpochMillis), Instant.ofEpochMilli(post.postedAtEpochMillis), count),
                )
            }
            val scored = rank(scoredPosts, observations, RankingMode.POPULARITY, nowEpochMillis)
                .map { it.copy(post = originals.getValue(it.post.id)) }
            return scored + unknown.map { RankedPost(it, null, 0.0, 0.0, 0.0, false) }
        }
        if (posts.isEmpty()) return emptyList()
        val histories = observations.asSequence()
            .filter { isValidObservation(it, nowEpochMillis) }
            .groupBy { it.postId }
            .mapValues { (_, values) -> deduplicate(values) }
            .filterValues { it.isNotEmpty() }
        val latestByPost = histories.mapValues { (_, values) -> values.last() }
        val globalGrowthSlope = learnedGrowthSlope(histories)
        val intervals = collectIntervals(histories, nowEpochMillis)
        val intervalRateCap = robustRateCap(intervals.map { it.ratePerHour })
        val cappedIntervals = intervals.map { it.copy(ratePerHour = it.ratePerHour.coerceAtMost(intervalRateCap)) }
        val intervalsByPost = cappedIntervals.groupBy { it.postId }
        val intervalPostCount = intervalsByPost.size
        val trendPrior = cappedIntervals.map { it.ratePerHour }.takeIf { intervalPostCount >= 3 && it.isNotEmpty() }?.let(::median)
        val observedCommentRates = Percentiles(posts.mapNotNull { post ->
            latestByPost[post.id]?.let { observation -> coldDailyRate(post, observation.commentCount, observation.observedAtEpochMillis) }
        })
        val legacyRates = Percentiles(posts.map { it.dailyRate.coerceAtLeast(0.0) })
        val learnedByPost = sameAgePopularities(posts, histories, globalGrowthSlope, nowEpochMillis)

        data class Working(
            val post: PostEntity,
            val commentCount: Int?,
            val popularity: Double,
            val confidence: Double,
            val trendRaw: Double,
            val trendObserved: Boolean,
        )

        val working = posts.map { post ->
            val latest = latestByPost[post.id]
            val commentCount = latest?.commentCount
            val coldPopularity = if (latest != null) {
                observedCommentRates.of(coldDailyRate(post, latest.commentCount, latest.observedAtEpochMillis))
            } else {
                legacyRates.of(post.dailyRate.coerceAtLeast(0.0))
            }
            val learned = learnedByPost[post.id]
            val popularityConfidence = learned?.second ?: 0.0
            val popularity = 100.0 * if (learned == null) coldPopularity else (1.0 - popularityConfidence) * coldPopularity + popularityConfidence * learned.first
            val ownIntervals = intervalsByPost[post.id].orEmpty()
            val trendObserved = ownIntervals.isNotEmpty()
            val latestObservedAt = latest?.observedAtEpochMillis
            val freshness = freshnessDecay(latestObservedAt, nowEpochMillis)
            val trendRaw = if (trendObserved) {
                weightedRecentRate(ownIntervals, nowEpochMillis) * (1.0 + 0.25 * accelerationBoost(ownIntervals)) * freshness
            } else {
                val coldHourly = if (latest != null) coldDailyRate(post, latest.commentCount, latest.observedAtEpochMillis) / 24.0 else post.dailyRate.coerceAtLeast(0.0) / 24.0
                val learnedWeight = if (trendPrior == null) 0.0 else intervalPostCount / (intervalPostCount + 20.0)
                ((1.0 - learnedWeight) * coldHourly + learnedWeight * (trendPrior ?: 0.0)) * freshness
            }
            Working(post, commentCount, popularity, popularityConfidence, trendRaw, trendObserved)
        }
        val positiveTrendValues = Percentiles(working.map { it.trendRaw.coerceAtLeast(0.0) })
        return working.map { item ->
            val trendScore = if (item.trendRaw <= 0.0) 0.0 else 100.0 * positiveTrendValues.of(item.trendRaw)
            RankedPost(item.post, item.commentCount, item.popularity.coerceIn(0.0, 100.0), trendScore.coerceIn(0.0, 100.0), item.confidence.coerceIn(0.0, 1.0), item.trendObserved)
        }.sortedWith(
            compareByDescending<RankedPost> { if (mode == RankingMode.POPULARITY) it.popularityScore else it.trendingScore }
                .thenByDescending { it.commentCount ?: -1 }
                .thenByDescending { it.post.dailyRate }
                .thenByDescending { it.post.postedAtEpochMillis }
                .thenByDescending { it.post.id },
        )
    }

    private fun sameAgePopularities(
        posts: List<PostEntity>,
        histories: Map<String, List<RankObservationEntity>>,
        globalGrowthSlope: Double,
        nowEpochMillis: Long,
    ): Map<String, Pair<Double, Double>> {
        // A refresh samples every post at one instant. Posts of the same age have
        // exactly the same nearest peer observations and growth corrections.
        val visible = posts.mapTo(hashSetOf()) { it.id }
        val latest = histories.values.map { it.last() }
        val groups = latest.indices.filter { latest[it].postId in visible }.groupBy {
            logAge(latest[it].postedAtEpochMillis, latest[it].observedAtEpochMillis)
        }
        if (groups.isEmpty()) return emptyMap()

        data class Sample(val age: Double, val logCount: Double, val freshness: Double)
        val samples = histories.values.map { history ->
            history.map { point ->
                val days = max(0.0, (nowEpochMillis - point.observedAtEpochMillis) / DAY_MILLIS.toDouble())
                Sample(
                    logAge(point.postedAtEpochMillis, point.observedAtEpochMillis),
                    ln1p(point.commentCount.toDouble()),
                    exp(-LN_2 * days / 30.0),
                )
            }
        }
        val result = hashMapOf<String, Pair<Double, Double>>()
        for ((targetX, group) in groups) {
            val targets = group.toIntArray()
            val counts = DoubleArray(targets.size) { latest[targets[it]].commentCount.toDouble() }
            val total = DoubleArray(targets.size)
            val below = DoubleArray(targets.size)
            val sizes = IntArray(targets.size)
            // Keep the original history order for floating-point addition. Subtracting
            // self from a group total can change the last bit and break tied scores.
            for ((index, history) in samples.withIndex()) {
                val peer = history.minByOrNull { abs(it.age - targetX) } ?: continue
                val distance = abs(peer.age - targetX)
                if (distance > 1.5) continue
                val weight = exp(-distance / 0.55) * peer.freshness
                if (weight <= 0.01) continue
                val correction = (globalGrowthSlope * (targetX - peer.age)).coerceIn(-MAX_LOG_AGE_CORRECTION, MAX_LOG_AGE_CORRECTION)
                val adjusted = expm1((peer.logCount + correction).coerceAtLeast(0.0))
                for (i in targets.indices) {
                    if (index == targets[i]) continue
                    sizes[i]++
                    total[i] += weight
                    below[i] += when {
                        adjusted < counts[i] -> weight
                        adjusted == counts[i] -> weight * 0.5
                        else -> 0.0
                    }
                }
            }
            for (i in targets.indices) {
                if (total[i] <= 0.0) continue
                val percentile = (below[i] / total[i]).coerceIn(0.0, 1.0)
                val effective = total[i].coerceAtMost(sizes[i].toDouble())
                result[latest[targets[i]].postId] = percentile to effective / (effective + 20.0)
            }
        }
        return result
    }

    private fun learnedGrowthSlope(histories: Map<String, List<RankObservationEntity>>): Double {
        val perPostSlopes = histories.values.mapNotNull { history ->
            if (history.size < 2) return@mapNotNull null
            val slopes = history.zipWithNext().mapNotNull { (first, second) ->
                if (second.commentCount < first.commentCount) return@mapNotNull null
                if (first.postedAtEpochMillis != second.postedAtEpochMillis) return@mapNotNull null
                val elapsedMillis = second.observedAtEpochMillis - first.observedAtEpochMillis
                if (elapsedMillis < MIN_GROWTH_INTERVAL_MILLIS || elapsedMillis > MAX_GROWTH_INTERVAL_MILLIS) return@mapNotNull null
                val dx = logAge(second.postedAtEpochMillis, second.observedAtEpochMillis) - logAge(first.postedAtEpochMillis, first.observedAtEpochMillis)
                if (dx <= 0.02) return@mapNotNull null
                ((ln1p(second.commentCount.toDouble()) - ln1p(first.commentCount.toDouble())) / dx).takeIf { it.isFinite() && it >= 0.0 }
            }
            slopes.takeIf { it.isNotEmpty() }?.let(::median)
        }
        if (perPostSlopes.size < 5) return 0.0
        val shrinkage = perPostSlopes.size / (perPostSlopes.size + 20.0)
        return (median(perPostSlopes) * shrinkage).coerceAtLeast(0.0)
    }

    private data class TrendInterval(val postId: String, val endEpochMillis: Long, val durationHours: Double, val ratePerHour: Double)

    private fun collectIntervals(histories: Map<String, List<RankObservationEntity>>, nowEpochMillis: Long): List<TrendInterval> = buildList {
        histories.forEach { (postId, history) ->
            if (history.size < 2) return@forEach
            history.zipWithNext().forEach { (first, second) ->
                if (first.postedAtEpochMillis != second.postedAtEpochMillis) return@forEach
                val elapsedHours = (second.observedAtEpochMillis - first.observedAtEpochMillis) / HOUR_MILLIS.toDouble()
                if (elapsedHours < MIN_TREND_INTERVAL_HOURS || elapsedHours > MAX_TREND_INTERVAL_HOURS) return@forEach
                if (second.observedAtEpochMillis < nowEpochMillis - TREND_LOOKBACK_MILLIS) return@forEach
                val delta = second.commentCount - first.commentCount
                if (delta < 0) return@forEach
                val rate = delta / elapsedHours
                if (rate.isFinite() && rate >= 0.0) add(TrendInterval(postId, second.observedAtEpochMillis, elapsedHours, rate))
            }
        }
    }

    private fun weightedRecentRate(intervals: List<TrendInterval>, nowEpochMillis: Long): Double {
        if (intervals.isEmpty()) return 0.0
        var weighted = 0.0
        var weightSum = 0.0
        intervals.forEach { interval ->
            val hoursOld = max(0.0, (nowEpochMillis - interval.endEpochMillis) / HOUR_MILLIS.toDouble())
            val weight = exp(-LN_2 * hoursOld / 24.0) * (24.0 / interval.durationHours).coerceAtMost(1.0)
            weighted += interval.ratePerHour * weight
            weightSum += weight
        }
        return if (weightSum > 0.0) weighted / weightSum else 0.0
    }

    private fun accelerationBoost(intervals: List<TrendInterval>): Double {
        val ordered = intervals.sortedBy { it.endEpochMillis }
        if (ordered.size < 2) return 0.0
        val previous = ordered[ordered.lastIndex - 1].ratePerHour
        val latest = ordered.last().ratePerHour
        if (latest <= previous) return 0.0
        return ((latest - previous) / max(previous, 1.0 / 24.0)).coerceIn(0.0, 1.0)
    }

    private fun robustRateCap(values: List<Double>): Double {
        val finite = values.filter { it.isFinite() && it >= 0.0 }
        if (finite.isEmpty()) return 10_000.0
        if (finite.size < 10) return max(100.0, finite.maxOrNull() ?: 100.0).coerceAtMost(10_000.0)
        val center = median(finite)
        val mad = median(finite.map { abs(it - center) })
        return (center + 12.0 * 1.4826 * mad).coerceAtLeast(1.0).coerceAtMost(10_000.0)
    }

    private fun isValidObservation(observation: RankObservationEntity, nowEpochMillis: Long): Boolean {
        if (observation.commentCount < 0 || observation.commentCount > 1_000_000) return false
        if (observation.postedAtEpochMillis <= 0L || observation.observedAtEpochMillis <= 0L) return false
        if (observation.observedAtEpochMillis + CLOCK_SKEW_MILLIS < observation.postedAtEpochMillis) return false
        if (observation.observedAtEpochMillis > nowEpochMillis + CLOCK_SKEW_MILLIS) return false
        if (observation.observedAtEpochMillis < nowEpochMillis - HISTORY_DAYS * DAY_MILLIS) return false
        return true
    }

    private fun deduplicate(values: List<RankObservationEntity>): List<RankObservationEntity> {
        if (values.size < 2) return values
        return values.groupBy { it.observedBucketEpochMillis }.values
            .mapNotNull { bucket -> bucket.maxByOrNull { it.observedAtEpochMillis } }
            .sortedBy { it.observedAtEpochMillis }
    }

    private fun coldDailyRate(post: PostEntity, comments: Int, atEpochMillis: Long): Double {
        val elapsedDays = max(1.0, (atEpochMillis - post.postedAtEpochMillis).coerceAtLeast(0L) / DAY_MILLIS.toDouble())
        return comments.coerceAtLeast(0) / elapsedDays
    }

    private fun logAge(postedAtEpochMillis: Long, observedAtEpochMillis: Long): Double {
        val ageHours = max(0.0, (observedAtEpochMillis - postedAtEpochMillis) / HOUR_MILLIS.toDouble())
        return ln(1.0 + ageHours) / LN_2
    }

    private fun freshnessDecay(observedAtEpochMillis: Long?, nowEpochMillis: Long): Double {
        if (observedAtEpochMillis == null) return 1.0
        val hoursOld = max(0.0, (nowEpochMillis - observedAtEpochMillis) / HOUR_MILLIS.toDouble())
        return exp(-LN_2 * hoursOld / 48.0)
    }

    private class Percentiles(population: List<Double>) {
        private val values = population.filter { it.isFinite() }.toDoubleArray().apply { sort() }

        fun of(value: Double): Double {
            if (values.isEmpty()) return 0.5
            // The midpoint of the strict and inclusive ranks gives half credit for ties.
            return 0.5 * (countBelow(value, false) + countBelow(value, true)) / values.size
        }

        private fun countBelow(value: Double, inclusive: Boolean): Int {
            var low = 0
            var high = values.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (values[mid] < value || (inclusive && values[mid] == value)) low = mid + 1 else high = mid
            }
            return low
        }
    }

    private fun median(values: List<Double>): Double {
        require(values.isNotEmpty())
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2.0
    }
}
