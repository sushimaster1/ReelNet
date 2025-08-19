package com.reelnet.app.util

import android.content.Context
import android.os.Environment
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class CsvLogger(ctx: Context, sessionId: String) {

    private val TAG = "CsvLogger"

    // Prefer app-specific external (visible via ADB/Device File Explorer; no permission needed)
    private val baseExternal: File? = try {
        ctx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
    } catch (t: Throwable) {
        Log.e(TAG, "getExternalFilesDir failed: ${t.message}")
        null
    }

    private val dir: File = try {
        File(baseExternal ?: ctx.filesDir, "ReelNet/sessions").apply { mkdirs() }
    } catch (t: Throwable) {
        Log.e(TAG, "mkdirs failed on external; falling back to internal. ${t.message}")
        File(ctx.filesDir, "ReelNet/sessions").apply { mkdirs() }
    }

    private val file = File(dir, "session_${sessionId}.csv")
    private var headerWritten = file.exists() && file.length() > 0
    private val lock = Any()

    init {
        try {
            if (!headerWritten) {
                FileOutputStream(file, true).bufferedWriter().use { w ->
                    val hdr = buildList {
                        add("session_id"); add("ts_ns")
                        repeat(64) { add("f$it") }
                        add("label")
                    }.joinToString(",")
                    w.appendLine(hdr)
                }
                headerWritten = true
            }
            Log.i(TAG, "CSV path ready: ${file.absolutePath}")
        } catch (t: Throwable) {
            Log.e(TAG, "Init failed: ${t.message}")
        }
    }

    suspend fun appendWindow(
        sessionId: String,
        tsNs: Long,
        features: FloatArray,
        label: Int
    ) = withContext(Dispatchers.IO) {
        try {
            synchronized(lock) {
                FileOutputStream(file, true).bufferedWriter().use { w ->
                    val row = buildString {
                        append(sessionId); append(',')
                        append(tsNs); append(',')
                        features.forEachIndexed { i, v ->
                            append(v.toString())
                            if (i != features.lastIndex) append(',')
                        }
                        append(','); append(label)
                    }
                    w.appendLine(row)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "appendWindow failed: ${t.message}")
        }
    }

    fun filePath(): String = file.absolutePath
}
