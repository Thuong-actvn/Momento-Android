package com.example.momento.core.di

import android.content.Context
import androidx.room.Room
import com.example.momento.core.crypto.LocalDataKeys
import com.example.momento.core.crypto.LocalFileCipher
import com.example.momento.core.database.DeferredOpenHelperFactory
import com.example.momento.core.database.MIGRATION_1_2
import com.example.momento.core.database.MIGRATION_2_3
import com.example.momento.core.database.MIGRATION_3_4
import com.example.momento.core.database.MomentoDatabase
import com.example.momento.feature.chat.data.local.ChatDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    private const val DATABASE_NAME = "momento.db"

    /**
     * The Room database is encrypted with SQLCipher (AES-256), keyed by [LocalDataKeys]. It caches
     * decrypted end-to-end encrypted messages, so it must not be readable outside the app.
     */
    @Provides
    @Singleton
    fun momentoDatabase(@ApplicationContext context: Context, keys: LocalDataKeys): MomentoDatabase {
        // Everything below runs on Room's first open (a background thread), not during injection.
        val encryptedHelpers = DeferredOpenHelperFactory { configuration ->
            System.loadLibrary("sqlcipher")
            val databaseKey = keys.databaseKey()
            val file = context.getDatabasePath(DATABASE_NAME)
            // The database is a cache that the app refills from the server. A plaintext file from an
            // older version, or one encrypted with a key that no longer exists, is deleted, not migrated.
            if (file.exists() && (isPlaintextSqlite(file) || keys.createdNewSecret)) {
                context.deleteDatabase(DATABASE_NAME)
            }
            // The helper keeps using the key array for later opens, so it is never zeroed.
            SupportOpenHelperFactory(databaseKey).create(configuration)
        }
        return Room.databaseBuilder(context, MomentoDatabase::class.java, DATABASE_NAME)
            .openHelperFactory(encryptedHelpers)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .build()
    }

    @Provides
    @Singleton
    fun localFileCipher(keys: LocalDataKeys): LocalFileCipher = LocalFileCipher { keys.fileKey() }

    @Provides
    fun chatDao(database: MomentoDatabase): ChatDao = database.chatDao()

    private fun isPlaintextSqlite(file: File): Boolean {
        val header = ByteArray(16)
        val read = file.inputStream().use { it.read(header) }
        return read == header.size && header.contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII))
    }
}
