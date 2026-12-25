package com.example.momento

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.momento.core.crypto.LocalFileCipher
import java.security.SecureRandom
import javax.crypto.spec.SecretKeySpec
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Measures the cost of the local-storage protections on a real device (median of [ROUNDS]):
 * plain SQLite, SQLCipher keyed with a passphrase (PBKDF2), and SQLCipher keyed with a raw key
 * (what the app uses), plus AES-256-GCM encryption of a Journal-preview-sized file.
 *
 * Run: adb shell am instrument -w -e class com.example.momento.LocalStorageBenchmark \
 *        com.example.momento.test/androidx.test.runner.AndroidJUnitRunner
 * Results are logged under the tag "MomentoBench" and returned in the instrumentation status.
 */
@RunWith(AndroidJUnit4::class)
class LocalStorageBenchmark {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun compareDatabaseEngines() {
        System.loadLibrary("sqlcipher")
        val secret = ByteArray(32).also(SecureRandom()::nextBytes)
        val hex = secret.joinToString("") { "%02x".format(it) }
        val engines = listOf(
            "sqlite_plain" to { FrameworkSQLiteOpenHelperFactory() as SupportSQLiteOpenHelper.Factory },
            "sqlcipher_pbkdf2" to { SupportOpenHelperFactory(hex.toByteArray()) as SupportSQLiteOpenHelper.Factory },
            "sqlcipher_rawkey" to { SupportOpenHelperFactory("x'$hex'".toByteArray()) as SupportSQLiteOpenHelper.Factory },
        )
        val report = Bundle()
        for ((name, factory) in engines) {
            val create = mutableListOf<Double>()
            val insert = mutableListOf<Double>()
            val reopen = mutableListOf<Double>()
            val query = mutableListOf<Double>()
            repeat(ROUNDS) {
                val file = "bench_$name.db"
                context.deleteDatabase(file)
                var helper = open(factory(), file)
                create += timed { helper.writableDatabase }
                insert += timed { insertMessages(helper.writableDatabase) }
                helper.close()
                helper = open(factory(), file)
                reopen += timed { helper.writableDatabase }
                query += timed { queryLatest(helper.writableDatabase) }
                helper.close()
                context.deleteDatabase(file)
            }
            val line = "%s create_ms=%.1f insert_%d_ms=%.1f reopen_ms=%.1f query_%dx50_ms=%.1f"
                .format(name, create.median(), MESSAGES, insert.median(), reopen.median(), QUERIES, query.median())
            Log.i(TAG, line)
            report.putString(name, line)
        }
        instrumentation.sendStatus(0, report)
    }

    @Test
    fun fileCipherCost() {
        val key = SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "AES")
        val cipher = LocalFileCipher { key }
        val preview = ByteArray(PREVIEW_BYTES).also(SecureRandom()::nextBytes)
        repeat(20) { cipher.decryptOrNull(cipher.encrypt(preview)) } // warm-up
        val encrypt = mutableListOf<Double>()
        val decrypt = mutableListOf<Double>()
        repeat(ROUNDS) {
            var encrypted = ByteArray(0)
            encrypt += timed { repeat(FILE_OPS) { encrypted = cipher.encrypt(preview) } } / FILE_OPS
            decrypt += timed { repeat(FILE_OPS) { cipher.decryptOrNull(encrypted) } } / FILE_OPS
        }
        val line = "aes_gcm_file_%dKB encrypt_ms=%.3f decrypt_ms=%.3f"
            .format(PREVIEW_BYTES / 1024, encrypt.median(), decrypt.median())
        Log.i(TAG, line)
        instrumentation.sendStatus(0, Bundle().apply { putString("file_cipher", line) })
    }

    private fun open(factory: SupportSQLiteOpenHelper.Factory, name: String): SupportSQLiteOpenHelper =
        factory.create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE messages (id TEXT PRIMARY KEY NOT NULL, peerId TEXT NOT NULL, content TEXT NOT NULL, createdAt INTEGER NOT NULL)")
                        db.execSQL("CREATE INDEX idx_messages_peer_time ON messages(peerId, createdAt)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )

    private fun insertMessages(db: SupportSQLiteDatabase) {
        db.beginTransaction()
        try {
            for (i in 0 until MESSAGES) {
                db.insert("messages", SQLiteDatabase.CONFLICT_REPLACE, ContentValues().apply {
                    put("id", "msg-$i")
                    put("peerId", "peer-${i % 10}")
                    put("content", "Tin nhắn thử số $i: tối nay đi ăn phở ở quán Thìn nhé, 7 giờ gặp nhau 😋")
                    put("createdAt", 1_798_000_000_000L + i)
                })
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun queryLatest(db: SupportSQLiteDatabase) {
        repeat(QUERIES) { q ->
            db.query("SELECT content FROM messages WHERE peerId = ? ORDER BY createdAt DESC LIMIT 50", arrayOf("peer-${q % 10}"))
                .use { cursor -> while (cursor.moveToNext()) cursor.getString(0) }
        }
    }

    private inline fun timed(block: () -> Unit): Double {
        val start = SystemClock.elapsedRealtimeNanos()
        block()
        return (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
    }

    private fun List<Double>.median(): Double = sorted().let { s -> if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }

    private companion object {
        const val TAG = "MomentoBench"
        const val ROUNDS = 7
        const val MESSAGES = 2000
        const val QUERIES = 200
        const val PREVIEW_BYTES = 100 * 1024
        const val FILE_OPS = 50
    }
}
