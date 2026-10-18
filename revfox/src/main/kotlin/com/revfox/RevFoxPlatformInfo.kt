package com.revfox

/**
 * The SDK an app is built with when it is not this one directly, such as the
 * RevFox Flutter plugin wrapping it.
 *
 * A wrapper sets it with [RevFox.setPlatformInfo] before [RevFox.initialize],
 * so customers report the wrapper as their `$sdk_version`, such as
 * `flutter 0.2.0`.
 */
public data class RevFoxPlatformInfo(
    /** The wrapper's name, such as `flutter`. */
    val flavor: String,
    /** The wrapper's own version. */
    val version: String,
)
