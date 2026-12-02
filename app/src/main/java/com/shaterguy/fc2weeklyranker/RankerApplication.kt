package com.shaterguy.fc2weeklyranker

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.room.Room
import com.shaterguy.fc2weeklyranker.data.AppDatabase
import com.shaterguy.fc2weeklyranker.data.SettingsStore
import com.shaterguy.fc2weeklyranker.domain.ContentMode
import com.shaterguy.fc2weeklyranker.network.AvseeClient
import com.shaterguy.fc2weeklyranker.network.WebViewApplicationPageTransport
import com.shaterguy.fc2weeklyranker.repo.AppRepository
import com.shaterguy.fc2weeklyranker.search.SearchDatabase
import com.shaterguy.fc2weeklyranker.search.SearchScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class RankerApplication : Application() {
    private val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        AppGraph.initialize(this)
        recoveryScope.launch { AppGraph.settings.migrateLegacyOfficialOrigins() }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                recoveryScope.launch { runCatching { AppGraph.repository.recoverDownloads() } }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}

object AppGraph {
    lateinit var database: AppDatabase
        private set
    internal lateinit var searchDatabase: SearchDatabase
        private set
    lateinit var settings: SettingsStore
        private set
    lateinit var httpClient: OkHttpClient
        private set
    lateinit var sourceClient: AvseeClient
        private set
    lateinit var repository: AppRepository
        private set
    internal lateinit var searchScheduler: SearchScheduler
        private set

    fun initialize(app: Application) {
        if (::database.isInitialized) return
        database = Room.databaseBuilder(app, AppDatabase::class.java, "ranker.db")
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5)
            .build()
        searchDatabase = Room.databaseBuilder(app, SearchDatabase::class.java, "search.db")
            .addMigrations(SearchDatabase.MIGRATION_1_2, SearchDatabase.MIGRATION_2_3, SearchDatabase.MIGRATION_3_4, SearchDatabase.MIGRATION_4_5)
            .build()
        settings = SettingsStore(app)
        httpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()
        sourceClient = AvseeClient(
            httpClient,
            applicationPageTransport = WebViewApplicationPageTransport(
                app,
                configuredOrigins = {
                    ContentMode.entries.map { mode -> settings.baseUrl(mode).first() }.toSet()
                },
                hasUsableSearchResults = { html, pageUrl ->
                    sourceClient.hasUsableApplicationSearchResults(html, pageUrl)
                },
            ),
        )
        repository = AppRepository(app, database, settings, sourceClient)
        searchScheduler = SearchScheduler(app)
    }
}
