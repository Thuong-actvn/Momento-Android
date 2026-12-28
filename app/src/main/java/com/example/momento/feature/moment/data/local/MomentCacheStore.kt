package com.example.momento.feature.moment.data.local

import android.graphics.Bitmap
import com.example.momento.core.realtime.RealtimeNetworkMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import androidx.room.withTransaction
import com.example.momento.core.database.MomentoDatabase
import com.example.momento.core.user.data.CurrentUserStore
import com.example.momento.core.user.domain.model.PublicProfile
import com.example.momento.feature.moment.domain.model.CursorPage
import com.example.momento.feature.moment.domain.model.Moment
import com.example.momento.feature.moment.domain.model.MyJournalPhoto
import java.io.File
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.serialization.json.Json

@Singleton
class MomentCacheStore @Inject constructor(
    private val database: MomentoDatabase,
    private val users: CurrentUserStore,
    private val memory: MomentMemoryStore,
    private val previews: JournalPreviewStore,
    scope: CoroutineScope,
    network: RealtimeNetworkMonitor,
) {
    private val reconcileLock = Mutex()
    private var reconciledGeneration: Long? = null
    internal var transactionMeasured: ((Long) -> Unit)? = null
    internal val saves = PreviewSaveCoordinator(scope, users, network, previews.policy, ::persistPreview)

    private val dao = database.momentCacheDao()
    private var blockedGeneration: Long? = null
    private val blockedOwners = mutableSetOf<String>()

    @OptIn(ExperimentalCoroutinesApi::class)
    val photos: Flow<List<MyJournalPhoto>> = users.observeSession().flatMapLatest { session ->
        val accountId = session?.userId
        if (accountId == null) {
            flowOf(emptyList())
        } else {
            cleanExpired(session)
            combine(dao.observePhotos(accountId), memory.observeRemovedPhotoIds(session)) { rows, removedIds ->
                if (users.sessionVersion.value == session.generation) {
                    val photos = rows.filterNot { it.photoId in removedIds }.map { it.toJournalPhoto() }
                    if (users.sessionVersion.value == session.generation) photos else emptyList()
                } else {
                    emptyList()
                }
            }.onStart { emit(emptyList()) }
        }
    }.distinctUntilChanged()

    suspend fun getSyncState(session: CurrentUserStore.Session): MyJournalSyncStateEntity? {
        val accountId = checkNotNull(session.userId)
        return dao.getSyncState(accountId)
    }

    suspend fun getPhoto(session: CurrentUserStore.Session, photoId: String): MyJournalPhoto? {
        val accountId = checkNotNull(session.userId)
        cleanExpired(session)
        if (photoId in memory.removedPhotoIds(session)) return null
        val photo = dao.getPhotos(accountId, listOf(photoId)).firstOrNull()
        return photo?.toJournalPhoto()
    }

    private fun MutableList<CachedMomentEntity>.retain(
        previous: CachedMomentEntity?, photo: Moment,
    ): String? {
        if (previous == null) return null
        if (previous.ownerId == photo.ownerId && previous.imageUrl == photo.imageUrl) {
            return previous.previewRelativePath
        }
        add(previous)
        return null
    }

    suspend fun savePhoto(session: CurrentUserStore.Session, photo: Moment): File? {
        var path: String? = null
        writeForSession(session) { accountId ->
            if (photo.id in memory.removedPhotoIds(session) || isOwnerBlocked(session, photo.ownerId)) {
                return@writeForSession
            }
            path = retain(dao.getPhotos(accountId, listOf(photo.id)).firstOrNull(), photo)
            dao.upsertPhotos(listOf(photo.toJournalRow(accountId, path)))
            trimCache(accountId)
        }
        return previews.find(checkNotNull(session.userId), photo.id, path)
    }

    suspend fun savePage(
        session: CurrentUserStore.Session,
        page: CursorPage<Moment>,
        saveOwnCursor: Boolean = true,
    ): CursorPage<Moment> {
        val retained = mutableMapOf<String, String>()
        writeForSession(session) { accountId ->
            // Retry any local deletion that failed after the server accepted it.
            val removedIds = memory.removedPhotoIds(session)
            for (ids in removedIds.chunked(500)) {
                removePhotos(accountId, ids)
            }

            val photos = page.data.filterNot { it.id in removedIds || isOwnerBlocked(session, it.ownerId) }
            if (photos.isNotEmpty()) {
                val previous = dao.getPhotos(accountId, photos.map { it.id }).associateBy { it.photoId }
                val rows = photos.map { photo ->
                    val oldPhoto = previous[photo.id]
                    val preview = retain(oldPhoto, photo)
                    if (preview != null) retained[photo.id] = preview
                    photo.toJournalRow(accountId, preview)
                }
                dao.upsertPhotos(rows)
            }

            if (saveOwnCursor) {
                val nextCursor = if (page.hasMore) page.nextCursor else null
                dao.upsertSyncState(MyJournalSyncStateEntity(accountId, nextCursor, page.hasMore))
            }
            trimCache(accountId)
        }
        if (retained.isEmpty()) return page
        val account = checkNotNull(session.userId)
        return page.copy(data = page.data.map { photo ->
            val path = retained[photo.id] ?: return@map photo
            photo.copy(preview = previews.find(account, photo.id, path))
        })
    }

    suspend fun getCachedPhotos(
        session: CurrentUserStore.Session,
        ownerId: String?,
        includeOwn: Boolean,
    ): List<Moment> {
        val accountId = checkNotNull(session.userId)
        cleanExpired(session)
        val removedIds = memory.removedPhotoIds(session)
        val photos = mutableListOf<Moment>()
        for (row in dao.getCachedPhotos(accountId, ownerId, includeOwn)) {
            if (row.photoId !in removedIds) photos.add(row.toJournalPhoto().moment)
        }
        return photos
    }

    internal fun offer(session: CurrentUserStore.Session, photo: Moment, quality: PreviewQuality, bitmap: Bitmap?) =
        saves.offer(session, photo, quality, bitmap)

    private suspend fun current(key: MomentMediaKey): CachedMomentEntity? {
        users.checkSession(key.session)
        if (key.photoId in memory.removedPhotoIds(key.session)) return null
        val row = dao.getPhotos(key.accountId, listOf(key.photoId)).singleOrNull() ?: return null
        if (!key.matches(row)) return null
        if (row.ownerId != row.accountId && row.cachedAt < System.currentTimeMillis() - FRIEND_CACHE_MILLIS) return null
        return row
    }

    private suspend fun persistPreview(key: MomentMediaKey, quality: PreviewQuality, bitmap: Bitmap?): File? {
        val account = key.accountId
        reconcileLock.withLock {
            if (reconciledGeneration != key.session.generation) {
                users.checkSession(key.session)
                previews.reconcile(account, dao.livePaths(account).toSet())
                reconciledGeneration = key.session.generation
            }
        }
        val before = current(key) ?: return null
        val old = before.previewRelativePath
        if (quality != PreviewQuality.DETAIL || JournalPreviewStore.detail(old)) {
            val saved = previews.find(account, key.photoId, old, authenticate = quality == PreviewQuality.DETAIL)
            if (saved != null) return saved
        }
        val input = bitmap ?: previews.loadBitmap(key.url, quality)
        val path = previews.newPath(account, key.photoId, quality)
        var published = false
        try {
            previews.write(account, key.photoId, path, input, quality)
            currentCoroutineContext().ensureActive()
            // Cancellation after commit must never remove the newly published file.
            withContext(NonCancellable) {
                published = database.withTransaction {
                    val started = System.nanoTime()
                    val row = current(key) ?: return@withTransaction false
                    if (row.previewRelativePath != old || isOwnerBlocked(key.session, key.ownerId)) {
                        return@withTransaction false
                    }
                    dao.updatePreview(account, key.photoId, path)
                    users.checkSession(key.session)
                    transactionMeasured?.invoke(System.nanoTime() - started)
                    true
                }
                if (published) previews.delete(account, key.photoId, old)
            }
            return if (published) previews.find(account, key.photoId, path) else null
        } finally {
            if (!published) withContext(NonCancellable) { previews.delete(account, key.photoId, path) }
        }
    }

    suspend fun saveFriends(session: CurrentUserStore.Session, friends: List<PublicProfile>) {
        writeForSession(session) { accountId ->
            val friendIds = friends.map { it.id }.toSet()
            val previousIds = dao.getFriends(accountId).map { it.id }
            for (id in previousIds) {
                if (id !in friendIds) deleteOwnerPhotos(session, accountId, id)
            }
            dao.deleteFriends(accountId)
            val cachedOwners = dao.getCachedPhotos(accountId, ownerId = null, includeOwn = false)
                .map { it.ownerId }.toSet()
            val retainedFriends = friends.filterNot { isOwnerBlocked(session, it.id) }
                .sortedBy { it.id !in cachedOwners }
                .take(MAX_CACHE_PHOTOS)
            val rows = retainedFriends.map { friend ->
                CachedMomentFriendEntity(
                    accountId, friend.id, friend.username, friend.displayName, friend.avatarUrl,
                    friend.createdAt.toString(),
                )
            }
            dao.upsertFriends(rows)
        }
    }

    suspend fun getFriends(session: CurrentUserStore.Session): List<PublicProfile> {
        val accountId = checkNotNull(session.userId)
        return dao.getFriends(accountId).map { row ->
            PublicProfile(row.id, row.username, row.displayName, row.avatarUrl, Instant.parse(row.createdAt))
        }
    }

    suspend fun removeFriend(session: CurrentUserStore.Session, ownerId: String) {
        writeForSession(session) { accountId ->
            deleteOwnerPhotos(session, accountId, ownerId)
            dao.deleteFriend(accountId, ownerId)
        }
    }

    private suspend fun MutableList<CachedMomentEntity>.deleteOwnerPhotos(session: CurrentUserStore.Session, accountId: String, ownerId: String) {
        if (blockedGeneration != session.generation) {
            blockedGeneration = session.generation
            blockedOwners.clear()
        }
        blockedOwners.add(ownerId)
        val photoIds = dao.getPhotoIdsForOwner(accountId, ownerId)
        for (photoId in photoIds) {
            memory.evict(session, photoId)
        }
        removePhotos(accountId, photoIds)
    }

    private fun isOwnerBlocked(session: CurrentUserStore.Session, ownerId: String): Boolean {
        return blockedGeneration == session.generation && ownerId in blockedOwners
    }

    private suspend fun cleanExpired(session: CurrentUserStore.Session) {
        writeForSession(session) { accountId -> trimCache(accountId) }
    }

    private suspend fun MutableList<CachedMomentEntity>.trimCache(accountId: String) {
        val cutoff = System.currentTimeMillis() - FRIEND_CACHE_MILLIS
        removePhotos(accountId, dao.getExpiredFriendPhotos(accountId, cutoff))
        removePhotos(accountId, dao.getExcessPhotos(accountId, MAX_CACHE_PHOTOS))
    }

    private suspend fun MutableList<CachedMomentEntity>.removePhotos(accountId: String, ids: List<String>) {
        if (ids.isEmpty()) return
        for (batch in ids.chunked(500)) {
            addAll(dao.getPhotos(accountId, batch))
            dao.deletePhotos(accountId, batch)
        }
    }

    internal suspend fun revokeSource(session: CurrentUserStore.Session, url: String) {
        writeForSession(session) { accountId ->
            val ids = dao.getPhotoIdsForSource(accountId, url)
            for (id in ids) memory.remove(session, id)
            removePhotos(accountId, ids)
        }
    }

    suspend fun deletePhoto(session: CurrentUserStore.Session, photoId: String) {
        writeForSession(session) { accountId ->
            removePhotos(accountId, listOf(photoId))
        }
    }

    private suspend fun writeForSession(
        session: CurrentUserStore.Session,
        write: suspend MutableList<CachedMomentEntity>.(String) -> Unit,
    ) {
        val retired = mutableListOf<CachedMomentEntity>()
        database.withTransaction {
            users.checkSession(session)
            retired.write(checkNotNull(session.userId))
            users.checkSession(session)
        }
        if (retired.isNotEmpty()) withContext(NonCancellable + Dispatchers.IO) {
            for (old in retired) {
                saves.cancelWhere { it.session.generation == session.generation && it.matches(old) }
                previews.invalidate(old.imageUrl)
                previews.delete(old.accountId, old.photoId, old.previewRelativePath)
            }
        }
    }

    private suspend fun CachedMomentEntity.toJournalPhoto(): MyJournalPhoto {
        val preview = previews.find(accountId, photoId, previewRelativePath)
        return MyJournalPhoto(moment = toMoment().copy(preview = preview), preview = preview)
    }

    private companion object {
        const val MAX_CACHE_PHOTOS = 200
        const val FRIEND_CACHE_MILLIS = 14 * 24 * 60 * 60 * 1_000L
    }
}

private fun Moment.toJournalRow(accountId: String, previewRelativePath: String?) = CachedMomentEntity(
    accountId = accountId,
    photoId = id,
    imageUrl = imageUrl,
    caption = caption,
    audienceType = audienceType,
    metadataJson = metadata?.toString(),
    createdAtEpochSecond = createdAt?.epochSecond,
    createdAtNano = createdAt?.nano ?: 0,
    previewRelativePath = previewRelativePath,
    ownerId = ownerId,
    cachedAt = System.currentTimeMillis(),
)

private fun CachedMomentEntity.toMoment() = Moment(
    id = photoId,
    ownerId = ownerId,
    imageUrl = imageUrl,
    caption = caption,
    audienceType = audienceType,
    metadata = metadataJson?.let(Json::parseToJsonElement),
    createdAt = createdAtEpochSecond?.let { Instant.ofEpochSecond(it, createdAtNano.toLong()) },
)
