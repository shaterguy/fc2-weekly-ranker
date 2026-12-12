package com.shaterguy.fc2weeklyranker.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.TreeMap

data class TagSearchSnapshot(
    val posts: List<RemoteTagPost>,
    val completedPages: Int,
    val totalPages: Int,
)

class TagSearchStreamer(
    http: OkHttpClient,
    private val parser: AvseeClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val retrySleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val http = http.newBuilder()
        .retryOnConnectionFailure(false)
        .build()
    private val networkPermits = Semaphore(MAX_CONCURRENT_HTTP_REQUESTS)

    fun search(
        baseUrl: String,
        query: String,
        boardTable: String = "javc",
        localId: (String) -> String = { it },
    ): Flow<TagSearchSnapshot> = flow {
        val term = query.trim()
        require(term.isNotEmpty()) { "태그를 입력해 주세요." }

        val firstUrl = parser.buildTagSearchUrl(baseUrl, term, 1, boardTable)
        val first = withContextIo {
            parser.readTagPage(firstUrl, null, boardTable)
        }
        val ordered = TreeMap<Long, RemoteTagPost>()
        val positionById = hashMapOf<String, Long>()
        var completed = 0
        var discoveredLastPage = first.totalPages

        // Out-of-order arrivals still take their canonical page/row position.
        // Only inspect and localize the new rows, retaining earlier duplicates.
        fun append(page: Int, parsed: TagPage): TagSearchSnapshot {
            parsed.posts.forEachIndexed { index, post ->
                val position = (page.toLong() shl 32) + index
                val existing = positionById[post.id]
                if (existing == null || existing > position) {
                    if (existing != null) ordered.remove(existing)
                    positionById[post.id] = position
                    val id = localId(post.id)
                    ordered[position] = if (id == post.id) post else post.copy(id = id)
                }
            }
            return TagSearchSnapshot(ordered.values.toList(), ++completed, discoveredLastPage)
        }

        emit(append(1, first))
        if (discoveredLastPage <= 1) return@flow

        coroutineScope {
            var nextPage = 2
            val inFlight = linkedMapOf<Int, Deferred<TagPage>>()

            fun launchMore() {
                while (inFlight.size < MAX_CONCURRENT_HTTP_REQUESTS && nextPage <= discoveredLastPage) {
                    val currentPage = nextPage++
                    inFlight[currentPage] = async(ioDispatcher) {
                        val pageUrl = parser.buildTagSearchUrl(baseUrl, term, currentPage, boardTable)
                        parser.readTagPage(pageUrl, firstUrl, boardTable)
                    }
                }
            }

            launchMore()
            while (inFlight.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val (completedPage, parsed) = select<Pair<Int, TagPage>> {
                    inFlight.forEach { (page, deferred) ->
                        deferred.onAwait { result -> page to result }
                    }
                }
                inFlight.remove(completedPage)
                discoveredLastPage = maxOf(discoveredLastPage, parsed.totalPages)
                launchMore()
                emit(append(completedPage, parsed))
            }
        }
    }.flowOn(ioDispatcher).buffer(0)

    private suspend fun <T> withContextIo(block: suspend () -> T): T =
        kotlinx.coroutines.withContext(ioDispatcher) { block() }

    private suspend fun fetch(url: String, referer: String? = null): String {
        val request = Request.Builder().url(url)
            .get()
            .header("User-Agent", AvseeClient.USER_AGENT)
            .header("Accept-Language", "ko-KR,ko;q=0.9,en;q=0.7")
            .apply { if (referer != null) header("Referer", referer) }
            .build()
        return retryTransientGet(sleep = retrySleep) {
            executeRequest(request)
        }
    }

    private suspend fun executeRequest(request: Request): String = networkPermits.withPermit {
        val call = http.newCall(request)
        try {
            runInterruptible(ioDispatcher) {
                call.execute().use { response ->
                    check(response.isSuccessful) { "HTTP_${response.code}" }
                    response.body.string()
                }
            }
        } catch (error: CancellationException) {
            call.cancel()
            throw error
        }
    }

    companion object {
        private const val MAX_CONCURRENT_HTTP_REQUESTS = 4
    }
}
