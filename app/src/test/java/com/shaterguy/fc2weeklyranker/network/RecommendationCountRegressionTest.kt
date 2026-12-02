package com.shaterguy.fc2weeklyranker.network

import java.time.Instant
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecommendationCountRegressionTest {
    private val client = AvseeClient(OkHttpClient())
    private val date = Instant.parse("2026-12-02T12:00:00Z")
    private val url = "https://example.test/javfc2/123"
    private val published = "<time itemprop='datePublished' datetime='2026-12-02T04:00:00Z'>12.02</time>"

    @Test
    fun searchKeepsTheCountSeparateFromAnAdjacentYear() {
        val html = """
            <div class='search-results'><div class='search-result'>
              <div class='search-result-title'><a href='/javfc2/123'>Fixture</a></div>
              <div class='search-result-meta'>댓글 5 <span>추천 </span><span>7</span><span>2026.12.02 16:07</span></div>
            </div></div>
        """.trimIndent()
        val item = client.parseSearchPage(html, "https://example.test/bbs/search.php?onetable=javfc2").posts.single()
        assertEquals(5, item.commentCount)
        assertEquals(7, item.recommendationCount)
    }

    @Test
    fun tagResultsUseTheSameFieldBoundariesAndKeepThousandsSeparators() {
        val html = """
            <div class='tag-results'><div class='tag-result'>
              <div class='tag-result-title'><a href='/javfc2/123'>Fixture</a></div>
              <div class='tag-result-meta'>댓글 4 조회 30 <span>추천수</span><strong>1,234</strong><span>2028.01.02 11:30</span></div>
            </div></div>
        """.trimIndent()
        val item = client.parseTagPage(html, "https://example.test/bbs/tag.php?q=fixture&onetable=javfc2", "javfc2", date).posts.single()
        assertEquals(1234, item.recommendationCount)
    }

    @Test
    fun aDateAfterAnEmptyRecommendationLabelIsNotACount() {
        val html = """
            <div class='search-results'><div class='search-result'>
              <div class='search-result-title'><a href='/javfc2/123'>Fixture</a></div>
              <div class='search-result-meta'><span>추천</span><span>2026.12.02 12:07</span></div>
            </div></div>
        """.trimIndent()
        assertNull(client.parseSearchPage(html, "https://example.test/bbs/search.php?onetable=javfc2").posts.single().recommendationCount)
    }

    @Test
    fun detailPrefersTheActualButtonOverNeighboringCounters() {
        val html = """
            <h1>Fixture</h1>$published
            <div class='view-good'>댓글 11 / 조회 12</div>
            <div id='good_button'><strong>3,456</strong></div>
        """.trimIndent()
        val item = client.parseDetail(html, url, date, includeMedia = false)
        assertEquals(3456, item.detailRecommendationCount)
        assertEquals(3456, item.recommendationCount)
    }

    @Test
    fun detailDoesNotBorrowCommentOrViewCountWhenTheLikeFieldIsMissing() {
        val html = """
            <h1>Fixture</h1>$published
            <div class='view-head'><div class='panel-heading'><div class='ellipsis'>
              <i class='fa fa-thumbs-up'></i><span><i class='fa fa-comment'></i>11</span><span><i class='fa fa-eye'></i>12</span>
            </div></div></div>
            <div class='comments'>추천 65</div>
        """.trimIndent()
        val item = client.parseDetail(html, url, date, includeMedia = false)
        assertNull(item.detailRecommendationCount)
        assertEquals(0, item.recommendationCount)
    }

    @Test
    fun detailReadsTheTextImmediatelyAfterTheRecommendationIcon() {
        val html = """
            <h1>Fixture</h1>$published
            <div class='view-head'><div class='panel-heading'><div class='ellipsis'>
              <i class='fa fa-thumbs-up'></i> 2,468 <span><i class='fa fa-comment'></i>12</span>
            </div></div></div>
        """.trimIndent()
        val item = client.parseDetail(html, url, date, includeMedia = false)
        assertEquals(2468, item.detailRecommendationCount)
        assertEquals(2468, item.recommendationCount)
    }

    @Test
    fun anExplicitZeroIsNotMissingAndAnActualCountEqualToAYearIsKept() {
        val zero = client.parseDetail("<h1>Fixture</h1>$published<div id='wr_good'>0</div><div class='view-good'>11</div>", url, date)
        val year = client.parseDetail("<h1>Fixture</h1>$published<div id='wr_good'>2026</div>", url, date)
        assertEquals(0, zero.detailRecommendationCount)
        assertEquals(2026, year.detailRecommendationCount)
    }
}
