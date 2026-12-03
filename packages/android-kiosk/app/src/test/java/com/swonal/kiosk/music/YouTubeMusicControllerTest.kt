package com.swonal.kiosk.music

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class YouTubeMusicControllerTest {

    @Test
    fun `isAllowedUri permits youtube google https and about blank while blocking localhost and lan`() {
        assertTrue(YouTubeMusicPolicy.isAllowedUri("https://music.youtube.com"))
        assertTrue(YouTubeMusicPolicy.isAllowedUri("https://accounts.google.com/v3/signin/identifier"))
        assertTrue(YouTubeMusicPolicy.isAllowedUri("https://accounts.google.co.uk/signin"))
        assertTrue(YouTubeMusicPolicy.isAllowedUri("https://www.youtube.com/watch?v=123"))
        assertTrue(YouTubeMusicPolicy.isAllowedUri("about:blank"))

        assertFalse(YouTubeMusicPolicy.isAllowedUri("http://music.youtube.com"))
        assertFalse(YouTubeMusicPolicy.isAllowedUri("http://localhost:8080/callback"))
        assertFalse(YouTubeMusicPolicy.isAllowedUri("https://localhost:53013/api/integrations"))
        assertFalse(YouTubeMusicPolicy.isAllowedUri("http://127.0.0.1:53013"))
        assertFalse(YouTubeMusicPolicy.isAllowedUri("https://192.168.1.10/admin"))
        assertFalse(YouTubeMusicPolicy.isAllowedUri("https://swonal.local"))
        assertFalse(YouTubeMusicPolicy.isAllowedUri("https://evil.example.com/phish"))
    }

    @Test
    fun `isAllowedUri blocks dangerous schemes and empty uris`() {
        assertFalse(YouTubeMusicPolicy.isAllowedUri(null))
        assertFalse(YouTubeMusicPolicy.isAllowedUri(""))
        assertFalse(YouTubeMusicPolicy.isAllowedUri("   "))
        assertFalse(YouTubeMusicPolicy.isAllowedUri("javascript:alert(1)"))
        assertFalse(YouTubeMusicPolicy.isAllowedUri("file:///etc/passwd"))
        assertFalse(YouTubeMusicPolicy.isAllowedUri("content://com.android.contacts/data"))
        assertFalse(YouTubeMusicPolicy.isAllowedUri("intent://music.youtube.com#Intent;end"))
        assertFalse(YouTubeMusicPolicy.isAllowedUri("data:text/html,<h1>hi</h1>"))
    }

    @Test
    fun `clampProgressPermille handles edge cases cleanly`() {
        assertEquals(0, YouTubeMusicPolicy.clampProgressPermille(0L, 0L))
        assertEquals(0, YouTubeMusicPolicy.clampProgressPermille(-10L, 1000L))
        assertEquals(500, YouTubeMusicPolicy.clampProgressPermille(90_000L, 180_000L))
        assertEquals(1000, YouTubeMusicPolicy.clampProgressPermille(200_000L, 180_000L))
    }

    @Test
    fun `secondsToMs converts finite positive durations safely`() {
        assertEquals(0L, YouTubeMusicPolicy.secondsToMs(Double.NaN))
        assertEquals(0L, YouTubeMusicPolicy.secondsToMs(Double.POSITIVE_INFINITY))
        assertEquals(0L, YouTubeMusicPolicy.secondsToMs(-3.5))
        assertEquals(125_500L, YouTubeMusicPolicy.secondsToMs(125.5))
    }
}
