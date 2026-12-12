package com.shaterguy.fc2weeklyranker.domain

import com.shaterguy.fc2weeklyranker.data.PostEntity
import com.shaterguy.fc2weeklyranker.data.RankObservationEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptiveRankingBatchTest {
    private val now = 1_800_000_000_000L

    @Test
    fun sameAgeBatchSkipsSelfButCountsOffscreenPeersAndHalfTies() {
        val posts = listOf(post("a", 1), post("b", 1), post("c", 1))
        val observations = (posts + post("hidden", 1)).map { observation(it, if (it.id == "c") 1 else 0) }
        val ranked = AdaptiveRanking.rank(posts, observations, RankingMode.POPULARITY, now)
        assertEquals(listOf("c", "b", "a"), ranked.map { it.post.id })
        val confidence = 3.0 / 23.0
        ranked.forEach { assertEquals(confidence, it.popularityConfidence, 0.0) }
        assertEquals(100.0 * ((1 - confidence) * (2.5 / 3) + confidence), ranked.first().popularityScore, 0.0)
        ranked.drop(1).forEach { assertEquals(100.0 / 3, it.popularityScore, 1e-12) }
    }

    @Test
    fun groupedAndIndividualScoresAreIdenticalAcrossAgesAndHistoryLengths() {
        val posts = List(48) { post("visible-$it", 1 + it % 6) }
        // Equal daily rates keep the cold percentile at 0.5 even for individual queries.
        val observations = posts.map { observation(it, it.recommendationCount) } +
            List(40) { i ->
                val peer = post("other-$i", 1 + i % 10)
                listOf(observation(peer, i / 2, 12), observation(peer, i))
            }.flatten()
        val ranked = AdaptiveRanking.rank(posts, observations, RankingMode.POPULARITY, now)
        for (row in ranked) {
            val single = AdaptiveRanking.rank(listOf(row.post), observations, RankingMode.POPULARITY, now).single()
            assertEquals(single.popularityConfidence, row.popularityConfidence, 0.0)
            assertEquals(single.popularityScore, row.popularityScore, 0.0)
        }
    }

    private fun post(id: String, days: Int) = PostEntity(
        id, "https://fixture.invalid/$id", id, now - days * 86_400_000L, days, 1.0, "test", now,
    )

    private fun observation(post: PostEntity, count: Int, hoursAgo: Int = 0): RankObservationEntity {
        val observedAt = now - hoursAgo * 3_600_000L
        return RankObservationEntity("fixture", post.id, post.postedAtEpochMillis, count, observedAt, observedAt)
    }
}
