package com.example.momento.feature.auth.data.local

import androidx.room.withTransaction
import com.example.momento.core.database.MomentoDatabase
import com.example.momento.core.user.domain.model.CurrentUser
import com.example.momento.feature.auth.domain.repository.SavedAccount
import com.example.momento.feature.moment.data.local.JournalPreviewStore
import javax.inject.Inject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class OfflineSessionStore @Inject constructor(
    private val database: MomentoDatabase,
    private val previews: JournalPreviewStore,
) {
    private val sessions = database.offlineSessionDao()
    private val chat = database.chatDao()
    private val journal = database.momentCacheDao()

    suspend fun read(): SavedAccount? {
        val session = sessions.read() ?: return null
        return SavedAccount(session.firebaseUid, session.backendUserId, session.displayName)
    }

    suspend fun save(firebaseUid: String, user: CurrentUser) {
        check(user.isProfileCompleted)
        val expired = mutableSetOf<String>()
        database.withTransaction {
            val previous = sessions.read()
            if (previous != null &&
                (previous.firebaseUid != firebaseUid || previous.backendUserId != user.id)
            ) {
                expired += deleteAccountCache(previous.backendUserId)
            }
            sessions.save(
                OfflineSessionEntity(
                    firebaseUid = firebaseUid,
                    backendUserId = user.id,
                    displayName = user.displayName?.takeIf { it.isNotBlank() } ?: user.username,
                )
            )
        }
        withContext(NonCancellable) {
            for (id in expired) previews.deleteAccount(id)
        }
    }

    suspend fun forget(activeUserId: String? = null) {
        val expired = mutableSetOf<String>()
        database.withTransaction {
            val savedUserId = sessions.read()?.backendUserId
            sessions.delete()
            if (savedUserId != null) {
                expired += deleteAccountCache(savedUserId)
            }
            if (activeUserId != null && activeUserId != savedUserId) {
                expired += deleteAccountCache(activeUserId)
            }
        }
        withContext(NonCancellable) {
            for (id in expired) previews.deleteAccount(id)
        }
    }

    private suspend fun deleteAccountCache(userId: String): String {
        chat.deleteConversations(userId)
        chat.deleteSyncState(userId)
        journal.deleteAccountPhotos(userId)
        journal.deleteFriends(userId)
        journal.deleteSyncState(userId)
        return userId
    }
}
