package com.revfox

/**
 * How much the SDK logs. Messages below the current level are dropped before
 * they are built. Set it before `initialize` to capture startup:
 *
 * ```kotlin
 * RevFox.logLevel = RevFoxLogLevel.DEBUG
 * ```
 */
public enum class RevFoxLogLevel {
    /** Everything, including high-volume tracing. */
    VERBOSE,

    /** Network requests and responses, state transitions. Use while integrating. */
    DEBUG,

    /** Notable events that are part of normal operation. */
    INFO,

    /** Recoverable problems worth looking at. */
    WARN,

    /** Failures. */
    ERROR,
}

/**
 * Receives every message at or above [RevFox.logLevel]. Replaces the default
 * handler, which writes to Logcat under the `RevFox` tag.
 */
public fun interface RevFoxLogHandler {
    public fun log(level: RevFoxLogLevel, message: String)
}
