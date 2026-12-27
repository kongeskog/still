package com.kongeskog.still.bridge

import org.signal.ringrtc.CallLinkRootKey
import java.net.URLDecoder
import java.util.Base64

/**
 * Parses, validates, extracts, and formats Signal Call Link URLs:
 * - `https://signal.link/call/#key=<root-key>`
 * - `sgnl://signal.link/call/#key=<root-key>`
 * - legacy variants without the trailing slash before `#`.
 */
object CallLinks {
    private const val ROOT_KEY_PARAM = "key"
    const val HTTPS_PREFIX = "https://signal.link/call/#key="
    private const val HTTPS_BASE = "https://signal.link/call/#"
    private const val SGNL_BASE = "sgnl://signal.link/call/#"
    private const val LEGACY_HTTPS_BASE = "https://signal.link/call#"
    private const val LEGACY_SGNL_BASE = "sgnl://signal.link/call#"

    private val KEY_CHARS = Regex("^[A-Za-z0-9-]+$")
    private val URL_IN_TEXT = Regex(
        """(?:https|sgnl)://signal\.link/call/?#[^\s]+""",
        RegexOption.IGNORE_CASE,
    )
    private const val TRAILING_PUNCTUATION = ".,!?;:)>]\"'"

    private fun hasValidPrefix(url: String): Boolean =
        url.startsWith(HTTPS_BASE, ignoreCase = true) ||
            url.startsWith(SGNL_BASE, ignoreCase = true) ||
            url.startsWith(LEGACY_HTTPS_BASE, ignoreCase = true) ||
            url.startsWith(LEGACY_SGNL_BASE, ignoreCase = true)

    /**
     * Extracts and validates the raw key string from a Signal Call Link URL without invoking
     * native RingRTC (safe for JVM unit tests and fast UI checks).
     */
    fun extractKeyString(rawUrl: String): String? {
        val url = rawUrl.trim()
        if (!hasValidPrefix(url)) return null

        val parts = url.split("#")
        if (parts.size != 2) return null

        val fragmentQuery = LinkedHashMap<String, String?>()
        for (part in parts[1].split("&")) {
            val kv = part.split("=")
            if (kv[0].isEmpty()) return null
            val key = try {
                URLDecoder.decode(kv[0], "UTF-8")
            } catch (_: IllegalArgumentException) {
                return null
            }
            val value = when (kv.size) {
                1 -> null
                2 -> try {
                    URLDecoder.decode(kv[1], "UTF-8")
                } catch (_: IllegalArgumentException) {
                    return null
                }
                else -> return null
            }
            fragmentQuery[key] = value
        }

        val keyValue = fragmentQuery[ROOT_KEY_PARAM] ?: return null
        if (keyValue.length < 16 || !KEY_CHARS.matches(keyValue)) return null
        return keyValue
    }

    /** Returns true if [url] is a syntactically valid Signal Call Link URL. */
    fun isCallLink(url: String): Boolean = extractKeyString(url) != null

    /**
     * Finds the first Signal Call Link URL inside arbitrary chat message text, stripping any
     * trailing prose punctuation, and returns a normalized `https://signal.link/call/#key=...` URL.
     */
    fun findInText(text: String): String? {
        for (match in URL_IN_TEXT.findAll(text)) {
            val candidate = match.value.trimEnd { it in TRAILING_PUNCTUATION }
            val key = extractKeyString(candidate)
            if (key != null) {
                return "$HTTPS_PREFIX$key"
            }
        }
        return null
    }

    /** Parses [url] into a RingRTC [CallLinkRootKey], or returns null if invalid. */
    fun parseRootKey(url: String): CallLinkRootKey? {
        val key = extractKeyString(url) ?: return null
        return try {
            CallLinkRootKey(key)
        } catch (_: Throwable) {
            null
        }
    }

    /** Canonical shareable URL for [rootKey]. */
    fun formatUrl(rootKey: CallLinkRootKey): String = "$HTTPS_PREFIX${rootKey.toUnredactedString()}"

    /** Canonical shareable URL for raw [rootKeyBytes] (16-byte V0 or 21-byte V1). */
    fun formatUrl(rootKeyBytes: ByteArray): String = formatUrl(CallLinkRootKey(rootKeyBytes))

    /** Standard Base64-encoded 32-byte room ID matching Rust `call_link_room_id_b64`. */
    fun roomIdString(rootKey: CallLinkRootKey): String =
        Base64.getEncoder().encodeToString(rootKey.deriveRoomId())

    /** Derives the Base64 room ID directly from a Signal Call Link URL, or null if invalid. */
    fun roomIdFromUrl(url: String): String? = parseRootKey(url)?.let(::roomIdString)
}
