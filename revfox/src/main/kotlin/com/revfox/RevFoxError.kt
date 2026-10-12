package com.revfox

/**
 * Every failure the SDK reports. [code] is stable and safe to branch on;
 * [message] is for people.
 */
public class RevFoxError(
    public val code: String,
    override val message: String,
    public val userInfo: Map<String, String> = emptyMap(),
) : Exception(message) {

    override fun toString(): String = "RevFoxError(code=$code, message=$message, userInfo=$userInfo)"

    override fun equals(other: Any?): Boolean =
        other is RevFoxError &&
            other.code == code &&
            other.message == message &&
            other.userInfo == userInfo

    override fun hashCode(): Int = (code.hashCode() * 31 + message.hashCode()) * 31 + userInfo.hashCode()
}
