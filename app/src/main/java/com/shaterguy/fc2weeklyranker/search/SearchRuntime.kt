package com.shaterguy.fc2weeklyranker.search

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Network
import android.os.Build
import android.os.PersistableBundle
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.shaterguy.fc2weeklyranker.AppGraph
import com.shaterguy.fc2weeklyranker.domain.ContentMode
import com.shaterguy.fc2weeklyranker.network.AvseeClient
import com.shaterguy.fc2weeklyranker.network.SearchPage
import com.shaterguy.fc2weeklyranker.network.safeApplicationFailureMessage
import com.shaterguy.fc2weeklyranker.network.retryTransientGet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID
import java.util.concurrent.TimeUnit

internal data class SearchRequest(
    val token: String,
    val query: String,
    val baseUrl: String,
    val sourceKey: String = ContentMode.FC2.sourceKey,
) {
    val mode: ContentMode
        get() = ContentMode.fromSourceKey(sourceKey)

    fun toPersistableBundle(): PersistableBundle = PersistableBundle().apply {
        putString(KEY_TOKEN, token)
        putString(KEY_QUERY, query)
        putString(KEY_BASE_URL, baseUrl)
        putString(KEY_SOURCE_KEY, sourceKey)
    }

    companion object {
        const val KEY_TOKEN = "search_token"
        const val KEY_QUERY = "search_query"
        const val KEY_BASE_URL = "search_base_url"
        const val KEY_SOURCE_KEY = "search_source_key"

        fun from(bundle: PersistableBundle): SearchRequest? {
            val token = bundle.getString(KEY_TOKEN)?.takeIf(String::isNotBlank) ?: return null
            val query = bundle.getString(KEY_QUERY)?.takeIf(String::isNotBlank) ?: return null
            val baseUrl = bundle.getString(KEY_BASE_URL)?.takeIf(String::isNotBlank) ?: return null
            val sourceKey = bundle.getString(KEY_SOURCE_KEY)?.takeIf(String::isNotBlank) ?: ContentMode.FC2.sourceKey
            return SearchRequest(token, query, baseUrl, sourceKey)
        }
    }
}

internal data class SearchScheduleResult(
    val request: SearchRequest,
    val scheduled: Boolean,
)

internal object SearchRuntimePolicy {
    private const val MAX_TOTAL_PAGES = 500
    private val MAX_RUNTIME_NANOS = TimeUnit.MINUTES.toNanos(10)

    fun validateTotalPages(totalPages: Int) {
        check(totalPages <= MAX_TOTAL_PAGES) {
            "검색 범위가 너무 큽니다: ${totalPages}페이지. 검색어를 더 구체적으로 입력해 주세요."
        }
    }

    fun ensureWithinRuntime(startedAtNanos: Long, nowNanos: Long) {
        check(nowNanos - startedAtNanos < MAX_RUNTIME_NANOS) {
            "검색 시간이 10분을 초과했습니다. 검색어를 더 구체적으로 입력한 뒤 다시 시도해 주세요."
        }
    }
}

internal object SearchRecoveryPolicy {
    fun shouldInterrupt(status: String, schedulerActive: Boolean?): Boolean =
        status == SearchStatus.RUNNING && schedulerActive == false
}

internal class DirectSearchExecution(
    private val scope: CoroutineScope,
    private val runner: suspend (SearchRequest) -> SearchRunResult,
) {
    private val lock = Any()
    private val executionGate = SearchExecutionGate()
    private var currentJob: Job? = null

    fun start(request: SearchRequest): Boolean = synchronized(lock) {
        cancelCurrentLocked()
        val generation = executionGate.begin(request.token)
        val task = scope.launch(start = CoroutineStart.LAZY) {
            runner(request)
        }
        currentJob = task
        task.invokeOnCompletion {
            synchronized(lock) {
                if (currentJob === task && executionGate.isCurrent(request.token, generation)) {
                    currentJob = null
                    executionGate.invalidate()
                }
            }
        }
        task.start().also { started ->
            if (!started) cancelCurrentLocked()
        }
    }

    fun cancelActive() = synchronized(lock) {
        cancelCurrentLocked()
    }

    fun cancel(token: String) = synchronized(lock) {
        if (executionGate.token == token) cancelCurrentLocked()
    }

    fun isActive(token: String): Boolean = synchronized(lock) {
        executionGate.token == token && currentJob?.isActive == true
    }

    private fun cancelCurrentLocked() {
        currentJob?.cancel()
        currentJob = null
        executionGate.invalidate()
    }
}

internal class SearchScheduler(private val context: Context) {
    private val execution = DirectSearchExecution(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        runner = { request -> SearchRunner.run(request) },
    )

    fun start(
        query: String,
        baseUrl: String,
        mode: ContentMode = ContentMode.FC2,
    ): SearchScheduleResult {
        val request = SearchRequest(
            token = UUID.randomUUID().toString(),
            query = query.trim(),
            baseUrl = baseUrl,
            sourceKey = mode.sourceKey,
        )
        require(request.query.isNotEmpty())
        cancelActive()
        return SearchScheduleResult(request, execution.start(request))
    }

    fun cancelActive() {
        execution.cancelActive()
        cancelLegacyJobs()
    }

    @SuppressLint("NewApi")
    fun cancel(token: String) {
        execution.cancel(token)
        runCatching {
            val workManager = WorkManager.getInstance(context)
            workManager.cancelAllWorkByTag(workTag(token))
            workManager.cancelUniqueWork(WORK_NAME)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                val scheduler = uidtScheduler()
                if (scheduler.getPendingJob(JOB_ID)?.extras?.getString(SearchRequest.KEY_TOKEN) == token) {
                    scheduler.cancel(JOB_ID)
                }
            }
        }
    }

    suspend fun isActive(token: String): Boolean = execution.isActive(token)

    private fun cancelLegacyJobs() {
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { uidtScheduler().cancel(JOB_ID) }
        }
    }

    @SuppressLint("NewApi")
    private fun uidtScheduler(): JobScheduler =
        context.getSystemService(JobScheduler::class.java).forNamespace(UIDT_NAMESPACE)

    companion object {
        private const val JOB_ID = 0x53454152
        private const val UIDT_NAMESPACE = "search"
        private const val WORK_NAME = "fc2-background-search"
        private const val WORK_TAG_PREFIX = "fc2-search-token:"

        internal fun workTag(token: String): String = "$WORK_TAG_PREFIX$token"
    }
}

internal object SearchNotifications {
    private const val CHANNEL_ID = "fc2_search"
    private const val NOTIFICATION_ID = 0x53454348

    fun ensureChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "FC2 검색", NotificationManager.IMPORTANCE_LOW).apply {
                description = "백그라운드 FC2 검색 진행 상태"
                setShowBadge(false)
            },
        )
    }

    fun notification(context: Context, query: String): Notification {
        ensureChannel(context)
        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("FC2 검색 중")
            .setContentText(query)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .build()
    }

    fun foregroundInfo(context: Context, query: String): ForegroundInfo =
        ForegroundInfo(
            NOTIFICATION_ID,
            notification(context, query),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )

    const val notificationId: Int = NOTIFICATION_ID
}

internal enum class SearchRunResult { COMPLETED, FAILED, STALE }

internal object SearchRunner {
    private const val PAGE_WINDOW = 4

    suspend fun run(request: SearchRequest, network: Network? = null): SearchRunResult {
        val dao = AppGraph.searchDatabase.searchDao()
        val client = BackgroundSearchClient(AppGraph.httpClient, AppGraph.sourceClient, network)
        return runPages(request, dao) { page ->
            client.searchPage(request.baseUrl, request.query, page, request.mode)
        }
    }

    // Observe errors in page order. A failed speculative read must not cancel a
    // preceding page before its results and resume cursor have been committed.
    internal suspend fun runPages(
        request: SearchRequest,
        dao: SearchDao,
        fetch: suspend (Int) -> SearchPage,
    ): SearchRunResult = supervisorScope {
        var session = dao.prepareSession(request)
        val startedAtNanos = System.nanoTime()
        val pending = mutableMapOf<Int, Deferred<SearchPage>>()
        var totalPages = session.totalPages.coerceAtLeast(1)
        val mode = request.mode

        try {
            while (session.token == request.token && session.status == SearchStatus.RUNNING) {
                currentCoroutineContext().ensureActive()
                val page = session.nextPage.coerceAtLeast(1)
                totalPages = maxOf(totalPages, session.totalPages)
                SearchRuntimePolicy.validateTotalPages(totalPages)
                // The last transaction may already have succeeded before a restart.
                if (page > totalPages) {
                    val completed = dao.complete(request.token, System.currentTimeMillis())
                    return@supervisorScope if (completed == 1) SearchRunResult.COMPLETED else SearchRunResult.STALE
                }
                SearchRuntimePolicy.ensureWithinRuntime(startedAtNanos, System.nanoTime())
                // A concurrent restart of the same token can advance the durable cursor.
                pending.keys.filter { it < page }.forEach { pending.remove(it)?.cancel() }
                for (number in page..minOf(totalPages, page + PAGE_WINDOW - 1)) {
                    pending.getOrPut(number) { async { fetch(number) } }
                }
                val parsed = pending.getValue(page).await()
                pending.remove(page)
                currentCoroutineContext().ensureActive()
                SearchRuntimePolicy.validateTotalPages(parsed.totalPages)
                totalPages = maxOf(totalPages, parsed.totalPages)
                val localizedPosts = parsed.posts.map { post ->
                    post.copy(id = mode.localPostId(post.id))
                }
                val stored = dao.storePage(
                    token = request.token,
                    page = page,
                    totalPages = totalPages,
                    posts = localizedPosts,
                    updatedAt = System.currentTimeMillis(),
                    sourceKey = request.sourceKey,
                )
                if (!stored) break
                session = dao.currentSession(request.sourceKey) ?: break
            }
            SearchRunResult.STALE
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            val message = safeApplicationFailureMessage(error)
            val failed = dao.fail(request.token, message, System.currentTimeMillis())
            if (failed == 1) SearchRunResult.FAILED else SearchRunResult.STALE
        } finally {
            pending.values.forEach { it.cancel() }
        }
    }
}

internal class BackgroundSearchClient(
    http: OkHttpClient,
    private val parser: AvseeClient,
    network: Network? = null,
    private val retrySleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val http = http.newBuilder()
        .retryOnConnectionFailure(false)
        .apply {
            network?.let { assignedNetwork ->
                socketFactory(assignedNetwork.socketFactory)
                dns(Dns { hostname -> assignedNetwork.getAllByName(hostname).toList() })
            }
        }
        .build()

    suspend fun searchPage(
        baseUrl: String,
        query: String,
        page: Int,
        mode: ContentMode = ContentMode.FC2,
    ): SearchPage = withContext(Dispatchers.IO) {
        val pageUrl = parser.buildSearchUrl(baseUrl, query, page, mode.boardTable)
        val firstUrl = parser.buildSearchUrl(baseUrl, query, 1, mode.boardTable)
        parser.readSearchPage(pageUrl, firstUrl.takeIf { page > 1 })
    }
}

internal class SearchWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo =
        SearchNotifications.foregroundInfo(applicationContext, inputData.getString(SearchRequest.KEY_QUERY).orEmpty())

    override suspend fun doWork(): Result {
        val request = SearchRequest(
            token = inputData.getString(SearchRequest.KEY_TOKEN) ?: return Result.failure(),
            query = inputData.getString(SearchRequest.KEY_QUERY) ?: return Result.failure(),
            baseUrl = inputData.getString(SearchRequest.KEY_BASE_URL) ?: return Result.failure(),
            sourceKey = inputData.getString(SearchRequest.KEY_SOURCE_KEY) ?: ContentMode.FC2.sourceKey,
        )
        try {
            setForeground(SearchNotifications.foregroundInfo(applicationContext, request.query))
        } catch (_: IllegalStateException) {
            AppGraph.searchDatabase.searchDao().fail(
                request.token,
                "백그라운드 검색을 실행 가능한 상태로 전환하지 못했습니다.",
                System.currentTimeMillis(),
            )
            return Result.failure()
        }
        return when (SearchRunner.run(request)) {
            SearchRunResult.COMPLETED, SearchRunResult.STALE -> Result.success()
            SearchRunResult.FAILED -> Result.failure()
        }
    }
}

internal class SearchExecutionGate {
    private var generation = 0L
    var token: String? = null
        private set

    fun begin(token: String): Long {
        generation += 1L
        this.token = token
        return generation
    }

    fun invalidate() {
        generation += 1L
        token = null
    }

    fun isCurrent(token: String, generation: Long): Boolean =
        this.token == token && this.generation == generation
}

class SearchJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentJob: Job? = null
    private val executionGate = SearchExecutionGate()

    @SuppressLint("NewApi")
    override fun onStartJob(params: JobParameters): Boolean {
        val request = SearchRequest.from(params.extras) ?: return false
        setNotification(
            params,
            SearchNotifications.notificationId,
            SearchNotifications.notification(applicationContext, request.query),
            JobService.JOB_END_NOTIFICATION_POLICY_REMOVE,
        )
        startOrReplace(params, request)
        return true
    }

    @SuppressLint("NewApi")
    override fun onNetworkChanged(params: JobParameters) {
        val request = SearchRequest.from(params.extras) ?: return
        if (executionGate.token != request.token) return
        startOrReplace(params, request)
    }

    @SuppressLint("NewApi")
    private fun startOrReplace(params: JobParameters, request: SearchRequest) {
        currentJob?.cancel()
        val generation = executionGate.begin(request.token)
        val task = scope.launch(start = CoroutineStart.LAZY) {
            SearchRunner.run(request, params.network)
            withContext(Dispatchers.Main.immediate) {
                if (executionGate.isCurrent(request.token, generation)) {
                    currentJob = null
                    executionGate.invalidate()
                    jobFinished(params, false)
                }
            }
        }
        currentJob = task
        task.start()
    }

    @SuppressLint("NewApi")
    override fun onStopJob(params: JobParameters): Boolean {
        val stoppedToken = params.extras.getString(SearchRequest.KEY_TOKEN)
        if (executionGate.token == stoppedToken) {
            currentJob?.cancel()
            currentJob = null
            executionGate.invalidate()
        }
        return params.stopReason !in setOf(
            JobParameters.STOP_REASON_USER,
            JobParameters.STOP_REASON_CANCELLED_BY_APP,
        )
    }

    override fun onDestroy() {
        currentJob?.cancel()
        currentJob = null
        executionGate.invalidate()
        scope.cancel()
        super.onDestroy()
    }
}
