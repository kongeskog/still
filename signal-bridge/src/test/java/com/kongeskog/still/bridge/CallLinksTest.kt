package com.kongeskog.still.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallLinksTest {
    private val v0Key = "crbn-mxzp-zprt-rxkr-mpqq-rtrr-cddc-bftt"
    private val v1Key = "crbnmxzp-zprtrxkr-mpqqrtrr-cddcbftt-bc-pprrrrqz"

    @Test
    fun parsesAllSupportedSignalCallLinkPrefixes() {
        assertEquals(v0Key, CallLinks.extractKeyString("https://signal.link/call/#key=$v0Key"))
        assertEquals(v0Key, CallLinks.extractKeyString("sgnl://signal.link/call/#key=$v0Key"))
        assertEquals(v0Key, CallLinks.extractKeyString("https://signal.link/call#key=$v0Key"))
        assertEquals(v0Key, CallLinks.extractKeyString("sgnl://signal.link/call#key=$v0Key"))
        assertEquals(v1Key, CallLinks.extractKeyString("https://signal.link/call/#key=$v1Key"))
        assertEquals(v0Key, CallLinks.extractKeyString("https://signal.link/call/#key=$v0Key&foo=bar"))
        assertEquals(v0Key, CallLinks.extractKeyString("https://signal.link/call/#foo=bar&key=$v0Key"))
        assertEquals(v1Key, CallLinks.extractKeyString("sgnl://signal.link/call#v=1&key=$v1Key"))
        assertTrue(CallLinks.isCallLink("https://signal.link/call/#key=$v1Key"))
    }

    @Test
    fun rejectsMalformedOrForeignUrls() {
        assertFalse(CallLinks.isCallLink("http://signal.link/call/#key=$v0Key"))
        assertFalse(CallLinks.isCallLink("https://evil.example/call/#key=$v0Key"))
        assertFalse(CallLinks.isCallLink("https://signal.link/call/#key="))
        assertFalse(CallLinks.isCallLink("https://signal.link/call/#key=short"))
        assertFalse(CallLinks.isCallLink("https://signal.link/call/#key=$v0Key#extra"))
        assertFalse(CallLinks.isCallLink("https://signal.link/call/#key=$v0Key&&a=1"))
        assertFalse(CallLinks.isCallLink("https://signal.link/call/#key=a=b=c"))
        assertFalse(CallLinks.isCallLink("https://signal.link/call/#other=$v0Key"))
    }

    @Test
    fun extractsNormalizedCallLinkFromChatMessageText() {
        val text = "Hey everyone, join our call here: https://signal.link/call/#key=$v1Key. See you soon!"
        assertEquals("https://signal.link/call/#key=$v1Key", CallLinks.findInText(text))

        val sgnlText = "Tap (sgnl://signal.link/call#key=$v0Key) now"
        assertEquals("https://signal.link/call/#key=$v0Key", CallLinks.findInText(sgnlText))

        assertNull(CallLinks.findInText("Check https://signal.org/download for updates"))
    }
}
