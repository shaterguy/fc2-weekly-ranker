package com.shaterguy.fc2weeklyranker.search

import com.shaterguy.fc2weeklyranker.network.RemoteSearchPost
import com.shaterguy.fc2weeklyranker.network.SearchPage
import com.shaterguy.fc2weeklyranker.network.isTransientNetworkError
import com.shaterguy.fc2weeklyranker.network.retryTransientGet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.SocketException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

class SearchRuntimeTest {
    private val request = SearchRequest("test", "needle", "https://fixture.invalid", "JAV")

    @Test
    fun `out of order replies extend pagination and commit in order with four reads at most`() = runTest {
        val dao = RecordingSearchDao()
        val responses = mutableListOf<Int>()
        var active = 0
        var peak = 0
        val result = SearchRunner.runPages(request, dao) { page ->
            peak = maxOf(peak, ++active)
            delay((9 - page) * 10L)
            active--
            responses += page
            SearchPage(listOf(RemoteSearchPost("$page", "/$page", "item")), if (page == 3) 8 else 6)
        }
        assertEquals(SearchRunResult.COMPLETED, result)
        assertEquals(4, peak)
        assertEquals(listOf(1, 5, 4, 3, 2), responses.take(5))
        assertEquals((1..8).toList(), dao.committed)
        assertEquals((1..8).map { "jav:$it" }, dao.rows.keys.toList())
    }

    @Test
    fun `later failure retains earlier pages and cancels speculative reads`() = runTest {
        val dao = RecordingSearchDao()
        val cancelled = mutableSetOf<Int>()
        val result = SearchRunner.runPages(request, dao) { page ->
            when (page) {
                1 -> SearchPage(emptyList(), 5)
                2 -> { delay(50); SearchPage(emptyList(), 5) }
                3 -> error("later failure")
                else -> try { awaitCancellation() } finally { cancelled += page }
            }
        }
        assertEquals(SearchRunResult.FAILED, result)
        assertEquals(listOf(1, 2), dao.committed)
        assertEquals(setOf(4, 5), cancelled)
        assertEquals(3, dao.session?.nextPage)
    }

    @Test
    fun `cancellation during prefetch leaves the cursor resumable and stale writes stop the window`() = runTest {
        val dao = RecordingSearchDao()
        val cancelled = mutableSetOf<Int>()
        val running = async {
            SearchRunner.runPages(request, dao) { page ->
                if (page == 1) SearchPage(emptyList(), 5)
                else try { awaitCancellation() } finally { cancelled += page }
            }
        }
        runCurrent()
        running.cancelAndJoin()
        assertEquals(setOf(2, 3, 4, 5), cancelled)
        assertEquals(2, dao.session?.nextPage)
        val resumed = SearchRunner.runPages(request, dao) { page ->
            if (page == 3) {
                delay(5)
                dao.session = dao.session!!.copy(token = "replacement")
            }
            SearchPage(emptyList(), 5)
        }
        assertEquals(SearchRunResult.STALE, resumed)
        assertEquals(listOf(1, 2), dao.committed)
        assertEquals("replacement", dao.session?.token)
        assertEquals(SearchStatus.RUNNING, dao.session?.status)
    }

    @Test
    fun `batch insert merges only duplicate hits preserving first appearance and page idempotency`() = runTest {
        val dao = RecordingSearchDao()
        val a = RemoteSearchPost("a", "/a", "original", 2, 4, null)
        val b = RemoteSearchPost("b", "/b", "other")
        val repeated = a.copy(title = "later", occurrenceCount = 3, commentCount = 1, recommendationCount = 8)
        dao.prepareSession(request)
        assertTrue(dao.storePage(request.token, 1, 2, listOf(a, b, repeated), 1L, request.sourceKey))
        assertTrue(dao.storePage(request.token, 2, 2, listOf(repeated), 2L, request.sourceKey))
        assertTrue(dao.storePage(request.token, 2, 2, listOf(repeated), 3L, request.sourceKey))
        assertEquals(listOf(3, 1), dao.batchSizes)
        assertEquals(listOf("a", "a"), dao.merged)
        assertEquals(a.copy(occurrenceCount = 8, recommendationCount = 8), dao.rows.getValue("a").toRemote())
        assertTrue(dao.rows.getValue("a").sequence < dao.rows.getValue("b").sequence)
        assertEquals(SearchRunResult.COMPLETED, SearchRunner.runPages(request, dao) { error("No extra page") })
    }

    @Test
    fun `excessive page count is rejected before requesting subsequent pages`() = runTest {
        val dao = RecordingSearchDao()
        val requested = mutableListOf<Int>()
        val result = SearchRunner.runPages(request, dao) { page ->
            requested += page
            SearchPage(emptyList(), 501)
        }
        assertEquals(SearchRunResult.FAILED, result)
        assertEquals(listOf(1), requested)
        assertTrue(dao.committed.isEmpty())
    }

    @Test
    fun `direct search execution invokes runner immediately and tracks activity`() = runTest {
        val started = CompletableDeferred<SearchRequest>()
        val release = CompletableDeferred<Unit>()
        val execution = DirectSearchExecution(this) { request ->
            started.complete(request)
            release.await()
            SearchRunResult.COMPLETED
        }
        val request = SearchRequest("alpha", "needle", "https://example.test")

        assertTrue(execution.start(request))
        runCurrent()

        assertSame(request, started.await())
        assertTrue(execution.isActive("alpha"))
        release.complete(Unit)
        runCurrent()
        assertFalse(execution.isActive("alpha"))
    }

    @Test
    fun `replacement cancels stale direct job without clearing the new token`() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val firstCancelled = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val secondCancelled = CompletableDeferred<Unit>()
        val execution = DirectSearchExecution(this) { request ->
            if (request.token == "first") {
                firstStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    firstCancelled.complete(Unit)
                }
            } else {
                secondStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    secondCancelled.complete(Unit)
                }
            }
        }

        assertTrue(execution.start(SearchRequest("first", "one", "https://example.test")))
        runCurrent()
        firstStarted.await()

        assertTrue(execution.start(SearchRequest("second", "two", "https://example.test")))
        runCurrent()
        firstCancelled.await()
        secondStarted.await()

        assertFalse(execution.isActive("first"))
        assertTrue(execution.isActive("second"))
        execution.cancel("first")
        assertTrue(execution.isActive("second"))

        execution.cancel("second")
        runCurrent()
        secondCancelled.await()
        assertFalse(execution.isActive("second"))
    }

    @Test
    fun `large global searches and excessive runtime fail explicitly`() {
        SearchRuntimePolicy.validateTotalPages(500)
        try {
            SearchRuntimePolicy.validateTotalPages(501)
            fail("expected global page bound failure")
        } catch (actual: IllegalStateException) {
            assertTrue(actual.message.orEmpty().contains("검색 범위가 너무 큽니다"))
        }

        SearchRuntimePolicy.ensureWithinRuntime(0L, TimeUnit.MINUTES.toNanos(9))
        try {
            SearchRuntimePolicy.ensureWithinRuntime(0L, TimeUnit.MINUTES.toNanos(10))
            fail("expected runtime bound failure")
        } catch (actual: IllegalStateException) {
            assertTrue(actual.message.orEmpty().contains("10분"))
        }
    }

    @Test
    fun `stale running session is interrupted only when scheduler absence is confirmed`() {
        assertTrue(SearchRecoveryPolicy.shouldInterrupt(SearchStatus.RUNNING, false))
        assertFalse(SearchRecoveryPolicy.shouldInterrupt(SearchStatus.RUNNING, true))
        assertFalse(SearchRecoveryPolicy.shouldInterrupt(SearchStatus.RUNNING, null))
        assertFalse(SearchRecoveryPolicy.shouldInterrupt(SearchStatus.COMPLETED, false))
    }

    @Test
    fun `work manager search tags are token specific`() {
        assertEquals("fc2-search-token:alpha", SearchScheduler.workTag("alpha"))
        assertEquals("fc2-search-token:beta", SearchScheduler.workTag("beta"))
    }

    @Test
    fun `software caused connection abort is transient`() {
        val abort = SocketException("Software caused connection abort")
        assertTrue(isTransientNetworkError(abort))
        assertTrue(isTransientNetworkError(IllegalStateException("wrapped", abort)))
    }

    @Test
    fun `tls certificate and cancellation failures still override socket abort`() {
        val ssl = SSLException("tls").apply { initCause(SocketException("abort")) }
        val certificate = CertificateException("certificate", SocketException("abort"))
        val cancellation = CancellationException("cancel").apply { initCause(SocketException("abort")) }

        assertFalse(isTransientNetworkError(ssl))
        assertFalse(isTransientNetworkError(certificate))
        assertFalse(isTransientNetworkError(cancellation))
    }

    @Test
    fun `search get retries transient abort twice and preserves cancellation`() = runTest {
        var attempts = 0
        val sleeps = mutableListOf<Long>()
        val value = retryTransientGet(
            delaysMillis = listOf(10L, 20L),
            sleep = { sleeps += it },
        ) {
            attempts += 1
            if (attempts < 3) throw SocketException("Software caused connection abort")
            "ok"
        }

        assertEquals("ok", value)
        assertEquals(3, attempts)
        assertEquals(listOf(10L, 20L), sleeps)

        val cancellation = CancellationException("cancel")
        try {
            retryTransientGet(delaysMillis = listOf(1L), sleep = { _ -> }) { throw cancellation }
            fail("expected cancellation")
        } catch (actual: CancellationException) {
            assertSame(cancellation, actual)
        }
    }

    @Test
    fun `same search token network restart invalidates stale completion`() {
        val gate = SearchExecutionGate()
        val first = gate.begin("session")
        val second = gate.begin("session")

        assertFalse(gate.isCurrent("session", first))
        assertTrue(gate.isCurrent("session", second))

        gate.invalidate()
        assertFalse(gate.isCurrent("session", second))
    }
}

// Keep the real prepareSession/storePage transactions and replace only the SQL operations.
private class RecordingSearchDao : SearchDao() {
    var session: SearchSessionEntity? = null
    val rows = linkedMapOf<String, SearchResultEntity>()
    val committed = mutableListOf<Int>()
    val batchSizes = mutableListOf<Int>()
    val merged = mutableListOf<String>()

    override fun observeSession(sourceKey: String): Flow<SearchSessionEntity?> = error("unused")
    override fun observeResults(sourceKey: String): Flow<List<SearchResultEntity>> = error("unused")
    override suspend fun currentSession(sourceKey: String) = session?.takeIf { it.sourceKey == sourceKey }
    override suspend fun upsertSession(session: SearchSessionEntity) { this.session = session }
    override suspend fun clearResults() = rows.clear()

    override suspend fun insertResults(results: List<SearchResultEntity>): List<Long> {
        batchSizes += results.size
        return results.map { if (rows.putIfAbsent(it.postId, it) == null) it.sequence else -1L }
    }

    override suspend fun updateResultCounts(
        token: String, postId: String, delta: Int, comments: Int?, recommendations: Int?,
    ): Int {
        val old = rows.getValue(postId)
        merged += postId
        rows[postId] = old.copy(
            occurrenceCount = old.occurrenceCount + delta,
            commentCount = listOfNotNull(old.commentCount, comments).maxOrNull(),
            recommendationCount = listOfNotNull(old.recommendationCount, recommendations).maxOrNull(),
        )
        return 1
    }

    override suspend fun updateProgress(
        token: String, sourceKey: String, nextPage: Int, totalPages: Int, updatedAt: Long,
    ): Int {
        committed += nextPage - 1
        session = session!!.copy(nextPage = nextPage, totalPages = totalPages)
        return 1
    }

    override suspend fun complete(token: String, updatedAt: Long) =
        finishRunning(token, SearchStatus.COMPLETED, "", updatedAt)
    override suspend fun fail(token: String, message: String, updatedAt: Long) =
        finishRunning(token, SearchStatus.FAILED, message, updatedAt)
    override suspend fun finishRunning(token: String, status: String, message: String, updatedAt: Long): Int {
        val current = session?.takeIf { it.token == token && it.status == SearchStatus.RUNNING } ?: return 0
        session = current.copy(status = status)
        return 1
    }
}
