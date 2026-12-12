package com.shaterguy.fc2weeklyranker.search

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.shaterguy.fc2weeklyranker.network.RemoteSearchPost
import kotlinx.coroutines.flow.Flow

internal const val SEARCH_RESULT_OCCURRENCE_MIGRATION_SQL =
    "ALTER TABLE search_results ADD COLUMN occurrenceCount INTEGER NOT NULL DEFAULT 1"

internal object SearchStatus {
    const val RUNNING = "RUNNING"
    const val COMPLETED = "COMPLETED"
    const val FAILED = "FAILED"
    const val CANCELLED = "CANCELLED"
    const val INTERRUPTED = "INTERRUPTED"
}

internal enum class SearchPageWriteDecision { APPLY, ALREADY_APPLIED, REJECT_FUTURE }

internal object SearchPageWritePolicy {
    fun decide(expectedNextPage: Int, incomingPage: Int): SearchPageWriteDecision = when {
        incomingPage < expectedNextPage -> SearchPageWriteDecision.ALREADY_APPLIED
        incomingPage > expectedNextPage -> SearchPageWriteDecision.REJECT_FUTURE
        else -> SearchPageWriteDecision.APPLY
    }
}

@Entity(tableName = "search_session")
internal data class SearchSessionEntity(
    @PrimaryKey val slot: Int = 1,
    val token: String,
    val query: String,
    val baseUrl: String,
    val status: String,
    val nextPage: Int,
    val totalPages: Int,
    val errorMessage: String?,
    val updatedAtEpochMillis: Long,
    @ColumnInfo(defaultValue = "'FC2'") val sourceKey: String = "FC2",
)

@Entity(
    tableName = "search_results",
    primaryKeys = ["sessionToken", "postId"],
    indices = [Index("sessionToken")],
)
internal data class SearchResultEntity(
    val sessionToken: String,
    val postId: String,
    val url: String,
    val title: String,
    val sequence: Long,
    @ColumnInfo(defaultValue = "1") val occurrenceCount: Int = 1,
    val commentCount: Int? = null,
    val recommendationCount: Int? = null,
) {
    fun toRemote(): RemoteSearchPost = RemoteSearchPost(postId, url, title, occurrenceCount, commentCount, recommendationCount)
}

@Dao
internal abstract class SearchDao {
    @Query("SELECT * FROM search_session WHERE slot = 1 AND sourceKey = :sourceKey LIMIT 1")
    abstract fun observeSession(sourceKey: String = "FC2"): Flow<SearchSessionEntity?>

    @Query(
        """
        SELECT r.* FROM search_results r
        INNER JOIN search_session s ON s.token = r.sessionToken
        WHERE s.slot = 1 AND s.sourceKey = :sourceKey
        ORDER BY r.sequence ASC
        """,
    )
    abstract fun observeResults(sourceKey: String = "FC2"): Flow<List<SearchResultEntity>>

    @Query("SELECT * FROM search_session WHERE slot = 1 AND sourceKey = :sourceKey LIMIT 1")
    abstract suspend fun currentSession(sourceKey: String = "FC2"): SearchSessionEntity?

    @Upsert
    protected abstract suspend fun upsertSession(session: SearchSessionEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertResults(results: List<SearchResultEntity>): List<Long>

    @Query(
        """
        UPDATE search_results
        SET occurrenceCount = occurrenceCount + :delta,
            commentCount = CASE WHEN :comments IS NOT NULL AND
                (commentCount IS NULL OR :comments > commentCount) THEN :comments ELSE commentCount END,
            recommendationCount = CASE WHEN :recommendations IS NOT NULL AND
                (recommendationCount IS NULL OR :recommendations > recommendationCount)
                THEN :recommendations ELSE recommendationCount END
        WHERE sessionToken = :token AND postId = :postId
        """,
    )
    protected abstract suspend fun updateResultCounts(
        token: String,
        postId: String,
        delta: Int,
        comments: Int?,
        recommendations: Int?,
    ): Int

    @Query("DELETE FROM search_results")
    protected abstract suspend fun clearResults()

    @Query(
        """
        UPDATE search_session
        SET nextPage = :nextPage, totalPages = :totalPages, errorMessage = NULL,
            updatedAtEpochMillis = :updatedAt
        WHERE slot = 1 AND token = :token AND sourceKey = :sourceKey AND status = 'RUNNING'
        """,
    )
    protected abstract suspend fun updateProgress(
        token: String,
        sourceKey: String,
        nextPage: Int,
        totalPages: Int,
        updatedAt: Long,
    ): Int

    @Query(
        """
        UPDATE search_session
        SET status = 'COMPLETED', errorMessage = NULL, updatedAtEpochMillis = :updatedAt
        WHERE slot = 1 AND token = :token AND status = 'RUNNING'
        """,
    )
    abstract suspend fun complete(token: String, updatedAt: Long): Int

    @Query(
        """
        UPDATE search_session
        SET status = 'FAILED', errorMessage = :message, updatedAtEpochMillis = :updatedAt
        WHERE slot = 1 AND token = :token AND status = 'RUNNING'
        """,
    )
    abstract suspend fun fail(token: String, message: String, updatedAt: Long): Int

    @Query(
        """
        UPDATE search_session
        SET status = :status, errorMessage = :message, updatedAtEpochMillis = :updatedAt
        WHERE slot = 1 AND token = :token AND status = 'RUNNING'
        """,
    )
    protected abstract suspend fun finishRunning(
        token: String,
        status: String,
        message: String,
        updatedAt: Long,
    ): Int

    suspend fun cancel(token: String, updatedAt: Long): Int =
        finishRunning(token, SearchStatus.CANCELLED, "검색을 중지했습니다.", updatedAt)

    suspend fun interrupt(token: String, updatedAt: Long): Int =
        finishRunning(
            token,
            SearchStatus.INTERRUPTED,
            "이전 검색 작업이 더 이상 실행 중이 아니어서 종료했습니다.",
            updatedAt,
        )

    @Transaction
    open suspend fun prepareSession(request: SearchRequest): SearchSessionEntity {
        currentSession(request.sourceKey)?.takeIf { it.token == request.token }?.let { return it }
        clearResults()
        return SearchSessionEntity(
            token = request.token,
            query = request.query,
            baseUrl = request.baseUrl,
            status = SearchStatus.RUNNING,
            nextPage = 1,
            totalPages = 0,
            errorMessage = null,
            updatedAtEpochMillis = System.currentTimeMillis(),
            sourceKey = request.sourceKey,
        ).also { upsertSession(it) }
    }

    @Transaction
    open suspend fun storePage(
        token: String,
        page: Int,
        totalPages: Int,
        posts: List<RemoteSearchPost>,
        updatedAt: Long,
        sourceKey: String = "FC2",
    ): Boolean {
        val current = currentSession(sourceKey)
        if (current?.token != token || current.status != SearchStatus.RUNNING) return false
        when (SearchPageWritePolicy.decide(current.nextPage, page)) {
            SearchPageWriteDecision.ALREADY_APPLIED -> return true
            SearchPageWriteDecision.REJECT_FUTURE -> return false
            SearchPageWriteDecision.APPLY -> Unit
        }
        if (posts.isNotEmpty()) {
            val baseSequence = page.toLong() * PAGE_SEQUENCE_STRIDE
            val rows = posts.mapIndexed { index, post ->
                require(post.occurrenceCount >= 1)
                SearchResultEntity(
                    sessionToken = token,
                    postId = post.id,
                    url = post.url,
                    title = post.title,
                    sequence = baseSequence + index,
                    occurrenceCount = post.occurrenceCount,
                    commentCount = post.commentCount,
                    recommendationCount = post.recommendationCount,
                )
            }
            // Room returns -1 only for ignored rows. Retain the first title and
            // sequence, merging counts only when the token already contains this ID.
            insertResults(rows).forEachIndexed { index, rowId ->
                if (rowId == -1L) {
                    val row = rows[index]
                    check(updateResultCounts(
                        token, row.postId, row.occurrenceCount, row.commentCount, row.recommendationCount,
                    ) == 1)
                }
            }
        }
        return updateProgress(token, sourceKey, page + 1, totalPages, updatedAt) == 1
    }

    companion object {
        private const val PAGE_SEQUENCE_STRIDE = 1_000_000L
    }
}

@Database(
    entities = [SearchSessionEntity::class, SearchResultEntity::class],
    version = 5,
    exportSchema = true,
)
internal abstract class SearchDatabase : RoomDatabase() {
    abstract fun searchDao(): SearchDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE search_session ADD COLUMN sourceKey TEXT NOT NULL DEFAULT 'FC2'")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE search_results ADD COLUMN commentCount INTEGER")
                db.execSQL("ALTER TABLE search_results ADD COLUMN recommendationCount INTEGER")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Earlier parsers could cache fused date/count values; keep hits and session progress.
                db.execSQL("UPDATE search_results SET recommendationCount = NULL WHERE recommendationCount IS NOT NULL")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(SEARCH_RESULT_OCCURRENCE_MIGRATION_SQL)
            }
        }
    }
}
