package com.example.momento.core.database

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper

/**
 * Builds the real open helper only when Room first opens the database.
 *
 * Room creates its open helper as soon as the database object is built, and Hilt builds it
 * during Application/Activity injection on the main thread. Creating the SQLCipher helper there
 * meant loading the 2 MB native library and unwrapping the key with the Android Keystore before
 * the first frame. Room opens the database on a background thread, so deferring the work to that
 * moment keeps the encryption cost off the startup path. [buildHelper] runs once, on first open.
 */
class DeferredOpenHelperFactory(
    private val buildHelper: (SupportSQLiteOpenHelper.Configuration) -> SupportSQLiteOpenHelper,
) : SupportSQLiteOpenHelper.Factory {

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        DeferredOpenHelper(configuration) { buildHelper(configuration) }

    private class DeferredOpenHelper(
        private val configuration: SupportSQLiteOpenHelper.Configuration,
        private val factory: () -> SupportSQLiteOpenHelper,
    ) : SupportSQLiteOpenHelper {
        private val lock = Any()

        @Volatile
        private var delegate: SupportSQLiteOpenHelper? = null
        private var writeAheadLogging: Boolean? = null

        private fun delegate(): SupportSQLiteOpenHelper =
            delegate ?: synchronized(lock) {
                delegate ?: factory().also { helper ->
                    writeAheadLogging?.let(helper::setWriteAheadLoggingEnabled)
                    delegate = helper
                }
            }

        override val databaseName: String? get() = configuration.name

        override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
            synchronized(lock) {
                val current = delegate
                if (current != null) current.setWriteAheadLoggingEnabled(enabled) else writeAheadLogging = enabled
            }
        }

        override val writableDatabase: SupportSQLiteDatabase get() = delegate().writableDatabase

        override val readableDatabase: SupportSQLiteDatabase get() = delegate().readableDatabase

        override fun close() {
            synchronized(lock) { delegate?.close() }
        }
    }
}
