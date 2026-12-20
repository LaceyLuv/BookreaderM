package org.bookreader.mobile.ui

import android.annotation.SuppressLint
import android.content.Context
import androidx.room.execSQL
import androidx.room.useWriterConnection
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.bookreader.mobile.database.AndroidDatabaseOwner
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/** Use order = 0 so the flag is set before the Compose rule launches MainActivity. */
class OnboardingTestSupport(private val firstLaunch: Boolean = false) : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        @SuppressLint("UseKtx")
        override fun evaluate() {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val prefs = app.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            val key = INITIAL_SETUP_COMPLETED_KEY
            val previous = prefs.all[key] as? Boolean
            fun write(value: Boolean?) {
                val edit = prefs.edit()
                if (value == null) edit.remove(key) else edit.putBoolean(key, value)
                check(edit.commit())
            }
            write(if (firstLaunch) null else true)
            try {
                if (!firstLaunch) {
                    base.evaluate()
                    return
                }
                val db = runBlocking { AndroidDatabaseOwner.borrow(app) }
                val original = runBlocking { db.readerSettingsDao().global() }
                try {
                    base.evaluate()
                } finally {
                    runBlocking {
                        if (original != null) db.readerSettingsDao().putGlobal(original)
                        else db.useWriterConnection {
                            it.execSQL("DELETE FROM reader_global_settings WHERE id = 'global'")
                        }
                    }
                }
            } finally {
                write(previous)
            }
        }
    }
}
