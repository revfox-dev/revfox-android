package com.revfox.internal

import android.util.Log
import com.revfox.RevFoxLogHandler
import com.revfox.RevFoxLogLevel

/**
 * Internal diagnostics. Consumers control verbosity through `RevFox.logLevel`
 * and can redirect output with `RevFox.logHandler`; state itself is observed
 * through `RevFox.customer` and typed `RevFoxException`s.
 */
internal val log = SdkLogger()

internal class SdkLogger {
    @Volatile var level: RevFoxLogLevel = DEFAULT_LEVEL

    /** `null` means the default handler. */
    @Volatile var handler: RevFoxLogHandler? = null

    fun verbose(message: () -> String) = emit(RevFoxLogLevel.VERBOSE, message)
    fun debug(message: () -> String) = emit(RevFoxLogLevel.DEBUG, message)
    fun info(message: () -> String) = emit(RevFoxLogLevel.INFO, message)
    fun warn(message: () -> String) = emit(RevFoxLogLevel.WARN, message)
    fun error(message: () -> String) = emit(RevFoxLogLevel.ERROR, message)

    private fun emit(level: RevFoxLogLevel, message: () -> String) {
        if (level < this.level) return
        (handler ?: DEFAULT_HANDLER).log(level, message())
    }

    companion object {
        val DEFAULT_LEVEL = RevFoxLogLevel.INFO

        private const val TAG = "RevFox"

        /** Logcat drops whatever follows roughly 4 KB of a single entry. */
        private const val MAX_ENTRY_LENGTH = 3_800

        val DEFAULT_HANDLER = RevFoxLogHandler { level, message ->
            chunks(message).forEach { chunk ->
                when (level) {
                    RevFoxLogLevel.VERBOSE -> Log.v(TAG, chunk)
                    RevFoxLogLevel.DEBUG -> Log.d(TAG, chunk)
                    RevFoxLogLevel.INFO -> Log.i(TAG, chunk)
                    RevFoxLogLevel.WARN -> Log.w(TAG, chunk)
                    RevFoxLogLevel.ERROR -> Log.e(TAG, chunk)
                }
            }
        }

        /**
         * Splits a message too long for one Logcat entry, such as a large
         * response body, into numbered parts so none of it is lost.
         */
        fun chunks(message: String): List<String> {
            if (message.length <= MAX_ENTRY_LENGTH) return listOf(message)
            val parts = message.chunked(MAX_ENTRY_LENGTH)
            return parts.mapIndexed { index, part -> "(${index + 1}/${parts.size}) $part" }
        }
    }
}
