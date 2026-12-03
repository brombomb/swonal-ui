package com.swonal.kiosk.music

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class YouTubeMusicControllerTest {

    @Test
    fun `isAllowedUri permits http https and about blank`() {
        assertTrue(YouTubeMusicPolicy.isAllowedUri("https://music.youtube.com"))
        assertTrue(YouTubeMusicPolicy.isAllowedUri("https://accounts.google.com/v3/signin/identifier"))
        assertTrue(YouTubeMusicPolicy.isAllowedUri("http://localhost:8080/callback"))
        assertTrue(YouTubeMusicPolicy.isAllowedUri("about:blank"))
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
