package com.shaterguy.fc2weeklyranker.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.shaterguy.fc2weeklyranker.AppGraph
import com.shaterguy.fc2weeklyranker.data.PostEntity
import com.shaterguy.fc2weeklyranker.domain.AdaptiveRanking
import com.shaterguy.fc2weeklyranker.domain.ContentMode
import com.shaterguy.fc2weeklyranker.domain.RankedPost
import com.shaterguy.fc2weeklyranker.domain.RankingMode
import com.shaterguy.fc2weeklyranker.network.RemotePost
import com.shaterguy.fc2weeklyranker.network.RemoteSearchPost
import com.shaterguy.fc2weeklyranker.network.configuredApplicationOrigin
import com.shaterguy.fc2weeklyranker.network.isTransientNetworkError
import com.shaterguy.fc2weeklyranker.repo.AppRepository
import com.shaterguy.fc2weeklyranker.search.SearchRecoveryPolicy
import com.shaterguy.fc2weeklyranker.search.SearchStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal const val SEARCH_SNAPSHOT_KEY = "search-cache-v1"

data class VideoSyncResult(
    val refreshStartedAtEpochMillis: Long,
    val hasActiveMedia: Boolean,
)

data class SearchProgress(
    val query: String,
    val completedPages: Int,
    val totalPages: Int,
    val showingPrevious: Boolean = false,
)

internal data class SavedApplicationOrigin(
    val mode: ContentMode,
    val baseUrl: String,
    val generation: Long,
)

internal data class FailedSearchOrigin(
    val requestKey: String,
    val mode: ContentMode,
    val baseUrl: String,
    val message: String,
)

internal sealed interface RetryIntent {
    data class Refresh(
        val targetAnchorMillis: Long,
        val refreshToken: Long,
        val repositoryToken: Long,
        val uiToken: Long,
        val mode: ContentMode,
    ) : RetryIntent
}

internal class ForegroundRetryCoordinator {
    private var foreground = false
    private var backgroundEpoch = 0L
    private var actionVersion = 0L
    private var actionStartBackgroundEpoch = 0L
    private var pending: RetryIntent? = null

    fun actionStarted(): Long {
        actionVersion += 1
        actionStartBackgroundEpoch = backgroundEpoch
        pending = null
        return actionVersion
    }

    fun retryStarted(): Long {
        actionStartBackgroundEpoch = backgroundEpoch
        return actionVersion
    }

    fun onBackground() {
        if (foreground) {
            foreground = false
            backgroundEpoch += 1
        }
    }

    fun onForeground(): RetryIntent? {
        if (foreground) return null
        foreground = true
        return pending.also { pending = null }
    }

    fun failed(intent: RetryIntent, startedActionVersion: Long): RetryIntent? {
        if (startedActionVersion != actionVersion) return null
        if (backgroundEpoch <= actionStartBackgroundEpoch) return null
        pending = intent
        return if (foreground) pending.also { pending = null } else null
    }

    fun invalidate() {
        actionVersion += 1
        actionStartBackgroundEpoch = backgroundEpoch
        pending = null
    }
}

internal class LatestOperationTracker {
    private var latest = 0L

    fun next(): Long {
        latest += 1
        return latest
    }

    fun isLatest(token: Long): Boolean = token == latest
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val repo = AppGraph.repository
    private val searchSource = AppGraph.sourceClient
    private val searchDao = AppGraph.searchDatabase.searchDao()
    private val page = MutableStateFlow(0)
    private val localAnchor = MutableStateFlow<Pair<ContentMode, Long>?>(null)
    private val mutableMessage = MutableStateFlow<String?>(null)
    private val loading = MutableStateFlow(false)
    private val mutableRankingMode = MutableStateFlow(RankingMode.POPULARITY)
    private val mutableContentMode = MutableStateFlow(ContentMode.FC2)
    private val mutableSavedApplicationOrigin = MutableStateFlow<SavedApplicationOrigin?>(null)
    private val mutableFailedSearchOrigin = MutableStateFlow<FailedSearchOrigin?>(null)
    private var contentModeInitialized = false
    private var applicationOriginGeneration = 0L
    private val mutableSearchResults = MutableStateFlow<List<RemoteSearchPost>>(emptyList())
    private val mutableSearchMessage = MutableStateFlow<String?>(null)
    private val searchLoading = MutableStateFlow(false)
    private val searchCancelling = MutableStateFlow(false)
    private val mutableSearchProgress = MutableStateFlow<SearchProgress?>(null)
    private val mutableSearchOpeningPostId = MutableStateFlow<String?>(null)
    private var currentSearchToken: String? = null
    private var submittedToken: String? = null
    private var completedQuery: Pair<SavedApplicationOrigin, String>? = null
    private val retryCoordinator = ForegroundRetryCoordinator()
    private val refreshOperations = LatestOperationTracker()
    private val uiOperations = LatestOperationTracker()
    private val probeRegistrationJobs = mutableMapOf<String, MutableList<Job>>()
    private val pagePrefetch = PagePrefetchCoordinator(viewModelScope) { mode, pageIndex ->
        repo.ensurePage(pageIndex, mode)
    }
    private var baseUrlSaveJob: Job? = null

    val pageIndex = page.stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    val message = mutableMessage.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val isLoading = loading.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val rankingMode = mutableRankingMode.stateIn(viewModelScope, SharingStarted.Eagerly, RankingMode.POPULARITY)
    val selectedContentMode = mutableContentMode.stateIn(viewModelScope, SharingStarted.Eagerly, ContentMode.FC2)
    val searchResults = mutableSearchResults.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val searchMessage = mutableSearchMessage.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val isSearchLoading = searchLoading.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val isSearchCancelling = searchCancelling.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val searchProgress = mutableSearchProgress.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val searchOpeningPostId = mutableSearchOpeningPostId.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    internal val savedApplicationOrigin = mutableSavedApplicationOrigin.asStateFlow()
    internal val failedSearchOrigin = mutableFailedSearchOrigin.asStateFlow()
    val baseUrl = combine(mutableContentMode, mutableSavedApplicationOrigin) { mode, saved ->
        saved?.takeIf { it.mode == mode }?.baseUrl.orEmpty()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val anchorEpochMillis = mutableContentMode
        .flatMapLatest { mode ->
            combine(repo.settings.anchorEpochMillis(mode), localAnchor) { stored, local ->
                local?.takeIf { it.first == mode }?.second ?: stored
            }
        }
        .filterNotNull()
        .stateIn(viewModelScope, SharingStarted.Eagerly, System.currentTimeMillis())
    val posts = combine(mutableContentMode, anchorEpochMillis, page) { mode, anchor, index ->
        Triple(mode, anchor, index)
    }.flatMapLatest { (mode, anchor, index) ->
        repo.posts(anchor, index, mode)
    }.map { currentPosts ->
        rankingVisiblePosts(currentPosts)
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val rankedPosts = mutableContentMode.flatMapLatest { mode ->
        val observationsForSort = rankingMode.flatMapLatest { sort ->
            val effectiveSort = if (mode != ContentMode.LTX && sort == RankingMode.RECOMMENDATIONS) {
                RankingMode.POPULARITY
            } else sort
            repo.rankingObservations(mode, effectiveSort == RankingMode.RECOMMENDATIONS)
                .map { effectiveSort to it }
        }
        combine(posts, anchorEpochMillis, observationsForSort) { currentPosts, anchor, data ->
            Triple(currentPosts, anchor, data)
        }.conflate().map { (currentPosts, anchor, data) ->
            val (sort, observations) = data
            AdaptiveRanking.rank(
                currentPosts.filter { it.sourceKey == mode.sourceKey },
                observations,
                sort,
                anchorEpochMillis = anchor,
            )
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList<RankedPost>())
    private val modeFavorites = mutableContentMode.flatMapLatest { mode -> repo.favorites(mode) }
    val favorites = combine(mutableContentMode, modeFavorites) { mode, currentFavorites ->
        currentFavorites.filter { it.sourceKey == mode.sourceKey }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val visitedPostIds = repo.visitedPostIds().stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    init {
        viewModelScope.launch { runCatching { repo.recoverDownloads() } }
        viewModelScope.launch {
            val storedMode = repo.settings.selectedContentMode.first()
            if (!contentModeInitialized) {
                mutableContentMode.value = storedMode
                contentModeInitialized = true
            }
            mutableContentMode.flatMapLatest { mode ->
                repo.settings.baseUrl(mode).map { mode to it }
            }.collect { (mode, storedUrl) ->
                if (mode != mutableContentMode.value) return@collect
                val origin = configuredApplicationOrigin(storedUrl)
                val previous = mutableSavedApplicationOrigin.value
                if (origin == null) {
                    mutableSavedApplicationOrigin.value = null
                } else if (previous == null || previous.mode != mode || previous.baseUrl != origin) {
                    applicationOriginGeneration += 1
                    mutableSavedApplicationOrigin.value = SavedApplicationOrigin(mode, origin, applicationOriginGeneration)
                }
            }
        }
        viewModelScope.launch {
            mutableContentMode.flatMapLatest { mode ->
                combine(
                    searchDao.observeSession(mode.sourceKey),
                    searchDao.observeResults(mode.sourceKey).map { rows ->
                        rows.firstOrNull()?.sessionToken to rows.map { it.toRemote() }
                    },
                ) { session, (token, results) ->
                    Triple(mode, session, if (session?.token == token) results else emptyList())
                }
            }.flowOn(Dispatchers.Default).collect { (mode, session, results) ->
                if (mode != mutableContentMode.value) return@collect
                if (submittedToken != null && session?.token != submittedToken) return@collect
                currentSearchToken = session?.token
                val origin = currentApplicationOrigin()
                val key = if (session != null && origin != null && origin.baseUrl == session.baseUrl && origin.mode == mode) {
                    origin to session.query
                } else null
                val keepPrevious = key != null && key == completedQuery &&
                    session?.status == SearchStatus.RUNNING && results.isEmpty()
                if (!keepPrevious) {
                    mutableSearchResults.value = results
                    completedQuery = key.takeIf { session?.status == SearchStatus.COMPLETED && results.isNotEmpty() }
                }
                searchLoading.value = session?.status == SearchStatus.RUNNING
                if (session?.status != SearchStatus.RUNNING) searchCancelling.value = false
                mutableSearchProgress.value = session?.let {
                    SearchProgress(
                        query = it.query,
                        completedPages = (it.nextPage - 1).coerceAtLeast(0),
                        totalPages = it.totalPages.coerceAtLeast(0),
                        showingPrevious = keepPrevious,
                    )
                }
                val sessionMessage = when {
                    session?.status == SearchStatus.FAILED ->
                        "검색 실패: ${session.errorMessage ?: "알 수 없는 오류"}"
                    session?.status == SearchStatus.CANCELLED ->
                        session.errorMessage ?: "검색을 중지했습니다."
                    session?.status == SearchStatus.INTERRUPTED ->
                        session.errorMessage ?: "이전 검색 작업을 종료했습니다. 새 검색을 시작할 수 있습니다."
                    session?.status == SearchStatus.COMPLETED && results.isEmpty() ->
                        "검색 결과가 없습니다."
                    else -> null
                }
                mutableFailedSearchOrigin.value = if (session != null && session.status == SearchStatus.FAILED && sessionMessage != null) {
                    FailedSearchOrigin(session.token, mode, session.baseUrl, sessionMessage)
                } else null
                mutableSearchMessage.value = sessionMessage
            }
        }
        viewModelScope.launch {
            val mode = mutableSavedApplicationOrigin.filterNotNull().first().mode
            val token = beginGeneralOperation()
            val anchor = repo.ensureAnchor(mode)
            if (!isCurrentModeOperation(mode, token)) return@launch
            localAnchor.value = mode to anchor
            if (loadPage(0, token, mode)) pagePrefetch.start(mode, 1)
        }
    }

    fun onAppForegrounded() {
        retryCoordinator.onForeground()?.let(::retry)
        reconcileSearchSession()
    }

    fun onAppBackgrounded() {
        retryCoordinator.onBackground()
    }

    fun selectContentMode(mode: ContentMode) {
        val previousMode = mutableContentMode.value
        if (mode == previousMode) return
        contentModeInitialized = true

        val previousSearchToken = currentSearchToken
        AppGraph.searchScheduler.cancelActive()
        baseUrlSaveJob?.cancel()
        pagePrefetch.cancel()
        refreshOperations.next()
        val token = beginGeneralOperation()
        page.value = 0
        localAnchor.value = null
        currentSearchToken = null
        submittedToken = null
        completedQuery = null
        mutableSearchResults.value = emptyList()
        mutableSearchMessage.value = null
        mutableFailedSearchOrigin.value = null
        mutableSearchProgress.value = null
        mutableSearchOpeningPostId.value = null
        searchLoading.value = false
        searchCancelling.value = false
        mutableSavedApplicationOrigin.value = null
        if (mode != ContentMode.LTX && mutableRankingMode.value == RankingMode.RECOMMENDATIONS) {
            mutableRankingMode.value = RankingMode.POPULARITY
        }
        mutableContentMode.value = mode

        viewModelScope.launch {
            previousSearchToken?.let { searchDao.cancel(it, System.currentTimeMillis()) }
            try {
                repo.settings.setSelectedContentMode(mode)
            } catch (error: Throwable) {
                if (isCurrentModeOperation(mode, token)) {
                    mutableSavedApplicationOrigin.value = null
                    mutableContentMode.value = previousMode
                    mutableMessage.value = "모드 저장 실패: ${safeMessage(error)}"
                }
                return@launch
            }
            if (!isCurrentModeOperation(mode, token)) return@launch
            val anchor = repo.ensureAnchor(mode)
            if (!isCurrentModeOperation(mode, token)) return@launch
            localAnchor.value = mode to anchor
            if (loadPage(0, token, mode)) pagePrefetch.start(mode, 1)
        }
    }

    fun olderPage() {
        val target = page.value + 1
        val mode = mutableContentMode.value
        val token = beginGeneralOperation()
        page.value = target
        viewModelScope.launch {
            if (loadPage(target, token, mode)) pagePrefetch.start(mode, target + 1)
        }
    }

    fun newerPage() {
        if (page.value == 0) return
        val target = page.value - 1
        val mode = mutableContentMode.value
        val token = beginGeneralOperation()
        page.value = target
        viewModelScope.launch {
            if (loadPage(target, token, mode)) pagePrefetch.start(mode, target + 1)
        }
    }

    fun selectRankingMode(mode: RankingMode) {
        mutableRankingMode.value = mode
    }

    fun refreshAnchor() {
        val mode = mutableContentMode.value
        pagePrefetch.cancel()
        page.value = 0
        val refreshToken = refreshOperations.next()
        val repositoryToken = repo.beginManualRefresh()
        val uiToken = uiOperations.next()
        val intent = RetryIntent.Refresh(
            targetAnchorMillis = System.currentTimeMillis(),
            refreshToken = refreshToken,
            repositoryToken = repositoryToken,
            uiToken = uiToken,
            mode = mode,
        )
        loading.value = false
        mutableMessage.value = null
        val startedAt = retryCoordinator.actionStarted()
        launchRefresh(intent, startedAt)
    }

    private fun launchRefresh(intent: RetryIntent.Refresh, startedAt: Long) {
        viewModelScope.launch {
            if (
                !refreshOperations.isLatest(intent.refreshToken) ||
                !uiOperations.isLatest(intent.uiToken) ||
                mutableContentMode.value != intent.mode
            ) return@launch
            loading.value = true
            var retryIntent: RetryIntent? = null
            try {
                val anchor = repo.manualRefresh(intent.targetAnchorMillis, intent.repositoryToken, intent.mode)
                if (
                    refreshOperations.isLatest(intent.refreshToken) &&
                    mutableContentMode.value == intent.mode
                ) {
                    localAnchor.value = intent.mode to anchor
                }
                if (isCurrentModeOperation(intent.mode, intent.uiToken)) {
                    mutableMessage.value = null
                    pagePrefetch.start(intent.mode, 1)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (
                    refreshOperations.isLatest(intent.refreshToken) &&
                    isCurrentModeOperation(intent.mode, intent.uiToken)
                ) {
                    mutableMessage.value = "작업 실패: ${safeMessage(error)}"
                    if (isTransientNetworkError(error)) {
                        retryIntent = retryCoordinator.failed(intent, startedAt)
                    }
                }
            } finally {
                if (isCurrentModeOperation(intent.mode, intent.uiToken)) loading.value = false
            }
            retryIntent?.let(::retry)
        }
    }

    internal fun searchRequestKey(): String? = currentSearchToken

    internal fun currentApplicationOrigin(): SavedApplicationOrigin? =
        mutableSavedApplicationOrigin.value?.takeIf { it.mode == mutableContentMode.value }

    internal fun isCurrentApplicationOrigin(origin: SavedApplicationOrigin): Boolean =
        currentApplicationOrigin() == origin

    fun searchPosts(query: String) {
        val term = query.trim()
        if (term.isEmpty()) {
            mutableSearchResults.value = emptyList()
            mutableSearchMessage.value = null
            mutableFailedSearchOrigin.value = null
            searchLoading.value = false
            return
        }
        if (searchCancelling.value) return

        val savedOrigin = currentApplicationOrigin() ?: return
        val mode = savedOrigin.mode
        uiOperations.next()
        loading.value = false
        mutableMessage.value = null
        val repeat = completedQuery == (savedOrigin to term) && mutableSearchResults.value.isNotEmpty()
        if (!repeat) {
            completedQuery = null
            mutableSearchResults.value = emptyList()
        }
        mutableSearchMessage.value = null
        mutableFailedSearchOrigin.value = null
        mutableSearchProgress.value = SearchProgress(term, 0, 0, showingPrevious = repeat)
        searchLoading.value = true

        val schedule = AppGraph.searchScheduler.start(term, savedOrigin.baseUrl, mode)
        currentSearchToken = schedule.request.token
        submittedToken = schedule.request.token
        if (!schedule.scheduled) {
            searchLoading.value = false
            mutableSearchMessage.value = "검색 실패: 백그라운드 검색 작업을 시작하지 못했습니다."
        }
        viewModelScope.launch {
            if (!isCurrentApplicationOrigin(savedOrigin) || currentSearchToken != schedule.request.token) return@launch
            searchDao.prepareSession(schedule.request)
            if (!schedule.scheduled) {
                searchDao.fail(
                    schedule.request.token,
                    "백그라운드 검색 작업을 시작하지 못했습니다.",
                    System.currentTimeMillis(),
                )
            }
        }
    }

    fun cancelSearch() {
        val token = currentSearchToken ?: return
        if (!searchLoading.value || searchCancelling.value) return
        searchCancelling.value = true
        viewModelScope.launch {
            try {
                searchDao.cancel(token, System.currentTimeMillis())
            } finally {
                AppGraph.searchScheduler.cancel(token)
                searchCancelling.value = false
            }
        }
    }

    private fun reconcileSearchSession() {
        val mode = mutableContentMode.value
        viewModelScope.launch {
            val session = searchDao.currentSession(mode.sourceKey) ?: return@launch
            if (session.status != SearchStatus.RUNNING) return@launch
            val active = AppGraph.searchScheduler.isActive(session.token)
            if (SearchRecoveryPolicy.shouldInterrupt(session.status, active)) {
                AppGraph.searchScheduler.cancel(session.token)
                searchDao.interrupt(session.token, System.currentTimeMillis())
            }
        }
    }

    private fun retry(intent: RetryIntent) {
        when (intent) {
            is RetryIntent.Refresh -> if (
                refreshOperations.isLatest(intent.refreshToken) &&
                isCurrentModeOperation(intent.mode, intent.uiToken)
            ) {
                launchRefresh(intent, retryCoordinator.retryStarted())
            }
        }
    }

    fun openSearchPost(post: RemoteSearchPost, onReady: (String) -> Unit) {
        if (mutableSearchOpeningPostId.value != null) return
        val mode = mutableContentMode.value
        uiOperations.next()
        loading.value = false
        mutableMessage.value = null
        mutableSearchMessage.value = null
        mutableFailedSearchOrigin.value = null
        val searchToken = currentSearchToken
        mutableSearchOpeningPostId.value = post.id
        viewModelScope.launch {
            try {
                ensureSearchPost(post, mode)
                if (searchToken == currentSearchToken && mutableContentMode.value == mode) {
                    mutableSearchMessage.value = null
                    onReady(post.id)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (searchToken == currentSearchToken && mutableContentMode.value == mode) {
                    mutableSearchMessage.value = "게시물 열기 실패: ${safeMessage(error)}"
                }
            } finally {
                if (mutableSearchOpeningPostId.value == post.id) mutableSearchOpeningPostId.value = null
            }
        }
    }

    fun toggleFavorite(postId: String) {
        val token = beginGeneralOperation()
        viewModelScope.launch { runOperation(token) { repo.toggleFavorite(postId) } }
    }

    fun openPost(postId: String) {
        viewModelScope.launch { repo.markPostVisited(postId) }
    }

    fun post(postId: String) = repo.post(postId)
    fun previousPost(postId: String) = repo.previousPost(postId)
    fun nextPost(postId: String) = repo.nextPost(postId)
    fun isFavorite(postId: String) = repo.isFavorite(postId)
    fun videos(postId: String) = repo.videos(postId)
    fun download(videoId: String) = repo.download(videoId)

    suspend fun loadVideos(postId: String): VideoSyncResult? {
        cancelPendingProbeRegistrations(probeRegistrationJobs.remove(postId))
        val refreshStartedAt = System.currentTimeMillis()
        val token = beginGeneralOperation()
        loading.value = true
        return try {
            val mode = contentModeForLocalPostId(postId)
            mutableSearchResults.value.firstOrNull { it.id == postId }?.let { ensureSearchPost(it, mode) }
            repo.loadVideos(postId)
            val current = repo.videos(postId).first()
            if (uiOperations.isLatest(token)) mutableMessage.value = null
            VideoSyncResult(
                refreshStartedAtEpochMillis = refreshStartedAt,
                hasActiveMedia = current.any {
                    it.sourceKind == AppRepository.SOURCE_DIRECT || it.sourceKind == AppRepository.SOURCE_IFRAME
                },
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (uiOperations.isLatest(token)) mutableMessage.value = "작업 실패: ${safeMessage(error)}"
            null
        } finally {
            if (uiOperations.isLatest(token)) loading.value = false
        }
    }

    fun registerProbedVideo(postId: String, url: String, referer: String, ordinal: Int) {
        val jobs = probeRegistrationJobs.getOrPut(postId) { mutableListOf() }
        jobs.removeAll { it.isCompleted }
        jobs += viewModelScope.launch { repo.registerProbedVideo(postId, url, referer, ordinal) }
    }

    fun queueDownload(videoId: String) { viewModelScope.launch { repo.queueDownload(videoId) } }
    fun pauseDownload(videoId: String) { viewModelScope.launch { repo.pauseDownload(videoId) } }
    fun stopDownload(videoId: String) { viewModelScope.launch { repo.stopDownload(videoId) } }

    fun saveBaseUrl(input: String) {
        baseUrlSaveJob?.cancel()
        val mode = mutableContentMode.value
        val token = beginGeneralOperation()
        baseUrlSaveJob = viewModelScope.launch {
            if (!isCurrentModeOperation(mode, token)) return@launch
            pagePrefetch.cancel()
            loading.value = true
            try {
                repo.setBaseUrl(input, mode).onSuccess {
                    if (isCurrentModeOperation(mode, token)) {
                        mutableMessage.value = "사이트 주소를 저장했습니다. 기준시각은 그대로 유지됩니다."
                    }
                }.onFailure {
                    if (isCurrentModeOperation(mode, token)) mutableMessage.value = "주소 저장 실패: ${safeMessage(it)}"
                }
            } finally {
                if (isCurrentModeOperation(mode, token)) loading.value = false
            }
        }
    }

    fun testConnection() {
        val mode = mutableContentMode.value
        val token = beginGeneralOperation()
        viewModelScope.launch {
            if (!isCurrentModeOperation(mode, token)) return@launch
            loading.value = true
            try {
                val result = repo.testCurrentBaseUrl(mode)
                if (isCurrentModeOperation(mode, token)) {
                    mutableMessage.value = result.fold(
                        { "게시판 연결에 성공했습니다." },
                        { "연결 실패: ${safeMessage(it)}" },
                    )
                }
            } finally {
                if (isCurrentModeOperation(mode, token)) loading.value = false
            }
        }
    }

    fun clearMessage() {
        uiOperations.next()
        loading.value = false
        retryCoordinator.invalidate()
        mutableMessage.value = null
    }

    fun clearSearchMessage() {
        mutableSearchMessage.value = null
        mutableFailedSearchOrigin.value = null
    }

    private suspend fun ensureSearchPost(post: RemoteSearchPost, mode: ContentMode) {
        val dao = AppGraph.database.postDao()
        val remoteId = mode.remotePostId(post.id)
        val localId = mode.localPostId(remoteId)
        if (dao.byId(localId) != null) return

        val detail = searchSource.loadDetail(post.url)
        check(detail.id == remoteId) { "검색 게시물 식별자가 일치하지 않습니다." }
        val candidate = searchPostEntity(detail, System.currentTimeMillis(), mode)
        AppGraph.database.withTransaction {
            if (dao.byId(localId) == null) dao.upsert(listOf(candidate))
        }
    }

    private fun beginGeneralOperation(): Long {
        val token = uiOperations.next()
        loading.value = false
        retryCoordinator.invalidate()
        mutableMessage.value = null
        return token
    }

    private fun isCurrentModeOperation(mode: ContentMode, token: Long): Boolean =
        mutableContentMode.value == mode && uiOperations.isLatest(token)

    private suspend fun loadPage(pageIndex: Int, token: Long, mode: ContentMode): Boolean {
        if (!isCurrentModeOperation(mode, token)) return false
        loading.value = true
        return try {
            val prefetched = pagePrefetch.consume(mode, pageIndex)
            if (!prefetched) repo.ensurePage(pageIndex, mode)
            if (isCurrentModeOperation(mode, token)) mutableMessage.value = null
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (isCurrentModeOperation(mode, token)) mutableMessage.value = "작업 실패: ${safeMessage(error)}"
            false
        } finally {
            if (isCurrentModeOperation(mode, token)) loading.value = false
        }
    }

    private suspend fun runOperation(token: Long, block: suspend () -> Unit): Boolean {
        if (!uiOperations.isLatest(token)) return false
        loading.value = true
        return try {
            block()
            if (uiOperations.isLatest(token)) mutableMessage.value = null
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (uiOperations.isLatest(token)) mutableMessage.value = "작업 실패: ${safeMessage(error)}"
            false
        } finally {
            if (uiOperations.isLatest(token)) loading.value = false
        }
    }

    private fun safeMessage(error: Throwable): String =
        if (isTransientNetworkError(error)) {
            "네트워크 연결이 불안정합니다. 연결을 확인한 뒤 다시 시도해 주세요."
        } else {
            error.message?.take(100) ?: error::class.java.simpleName
        }
}

internal fun searchPostEntity(
    detail: RemotePost,
    fetchedAtEpochMillis: Long,
    mode: ContentMode = ContentMode.FC2,
): PostEntity = PostEntity(
    id = mode.localPostId(detail.id),
    url = detail.url,
    title = detail.title,
    postedAtEpochMillis = detail.postedAt.toEpochMilli(),
    recommendationCount = 0,
    dailyRate = 0.0,
    snapshotKey = SEARCH_SNAPSHOT_KEY,
    fetchedAtEpochMillis = fetchedAtEpochMillis,
    sourceKey = mode.sourceKey,
)

internal fun rankingVisiblePosts(posts: List<PostEntity>): List<PostEntity> =
    posts.filterNot { it.snapshotKey == SEARCH_SNAPSHOT_KEY }

internal fun contentModeForLocalPostId(postId: String): ContentMode = when {
    postId.startsWith("jav:") -> ContentMode.JAV
    postId.startsWith("ltx:") -> ContentMode.LTX
    else -> ContentMode.FC2
}

internal fun cancelPendingProbeRegistrations(jobs: Collection<Job>?) {
    jobs?.forEach { it.cancel() }
}
