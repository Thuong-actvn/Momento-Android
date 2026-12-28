package com.example.momento.feature.moment.domain.repository

import android.graphics.Bitmap
import com.example.momento.feature.moment.domain.model.AudienceType
import com.example.momento.feature.moment.domain.model.CursorPage
import com.example.momento.feature.moment.domain.model.Moment
import com.example.momento.feature.moment.domain.model.MomentReaction
import com.example.momento.feature.moment.domain.model.MyJournalPhoto
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

interface MomentRepository {
    /** Moment đã tải trong phiên để hiển thị nhanh trước khi lấy dữ liệu mới. */
    val cachedMoments: Flow<Map<String, Moment>>

    suspend fun getMoment(photoId: String): Result<Moment>

    /** Omit cursor on the first page; pass back the server's nextCursor unchanged. */
    suspend fun getFeed(cursor: String? = null, limit: Int = 10): Result<CursorPage<Moment>>

    suspend fun getFriendFeed(
        friendId: String,
        cursor: String? = null,
        limit: Int = 10,
    ): Result<CursorPage<Moment>>

    suspend fun getMyMoments(cursor: String? = null, limit: Int = 10): Result<CursorPage<Moment>>

    val myJournalPhotos: Flow<List<MyJournalPhoto>>

    suspend fun getCachedJournalPhotos(ownerId: String?): Result<List<Moment>>

    /** Save the latest page to Room and return whether there are more pages. */
    suspend fun refreshMyJournal(): Result<Boolean>

    /** Save the page after the stored cursor and return whether there are more pages. */
    suspend fun loadMoreMyJournal(): Result<Boolean>

    suspend fun openJournalPhoto(photo: Moment): Result<MyJournalPhoto>

    /** Synchronous admission so a waiting coroutine never captures an unbudgeted bitmap. */
    fun offerMomentPreview(photo: Moment, bitmap: Bitmap, thumbnail: Boolean): kotlinx.coroutines.Deferred<File?>?

    /** CUSTOM with no viewers saves for the owner only. Uploads are never retried here. */
    suspend fun uploadMoment(
        image: File,
        mimeType: String,
        audienceType: AudienceType,
        caption: String? = null,
        audienceUserIds: List<String> = emptyList(),
        metadata: JsonObject? = null,
    ): Result<Moment>

    /** Each call creates a new reaction; the backend does not implement a heart toggle. */
    suspend fun reactToMoment(momentId: String, emoji: String): Result<Unit>

    /** Owner-only history, including reactions that have already been seen. Does not mark them as seen. */
    suspend fun getReactions(momentId: String): Result<List<MomentReaction>>

    /** Owner-only operation that also marks the returned reactions as seen. */
    suspend fun viewUnseenReactions(momentId: String): Result<List<MomentReaction>>

    suspend fun deleteMoment(momentId: String): Result<Unit>
}
