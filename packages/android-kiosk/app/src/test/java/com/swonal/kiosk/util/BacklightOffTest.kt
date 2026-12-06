package com.swonal.kiosk.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BacklightOffTest {

    private val led = BacklightOffPolicy.LED_BACKLIGHT

    /** An in-memory backlight node behind a fake root shell. */
    private class FakeIo(
        var nodes: MutableMap<String, Int> = mutableMapOf(BacklightOffPolicy.LED_BACKLIGHT to 255),
        var max: Int? = 255
    ) : BacklightIo {
        var rootWorks = true
        var directWorks = false
        /** A driver with a floor: writing 0 leaves this value instead. */
        var floor: Int? = null
        val calls = mutableListOf<String>()

        override fun listNodes(): List<BacklightNode>? {
            calls += "list"
            if (!rootWorks) return null
            return nodes.map { (path, value) -> BacklightNode(path, value, max) }
        }

        override fun writeZero(path: String): BacklightWrite? {
            calls += "zero"
            if (!rootWorks) return null
            val before = nodes[path] ?: return BacklightWrite(null, null)
            nodes[path] = floor ?: 0
            return BacklightWrite(before, nodes[path])
        }

        override fun restoreIfZero(path: String, value: Int): Int? {
            calls += "restore:$value"
            if (!rootWorks) return null
            if (nodes[path] == 0) nodes[path] = value
            return nodes[path]
        }

        override fun readDirect(path: String): Int? = if (directWorks) nodes[path] else null

        val rootCalls: Int get() = calls.size
    }

    private class FakeStore(var value: Int? = null) : BacklightRestoreStore {
        override fun load(): Int? = value
        override fun save(value: Int?) {
            this.value = value
        }
    }

    private val logs = mutableListOf<String>()

    private fun blanker(io: FakeIo, store: FakeStore = FakeStore()) = BacklightOff(io, store) { logs += it }

    // --- node selection ---------------------------------------------------------------------

    @Test
    fun `prefers the LED backlight, else the first backlight-class node, else none`() {
        val bl = BacklightNode("/sys/class/backlight/panel0/brightness", 100, 255)
        val bl2 = BacklightNode("/sys/class/backlight/panel1/brightness", 100, 255)
        val ledNode = BacklightNode(led, 10, 255)
        assertEquals(ledNode, BacklightOffPolicy.selectNode(listOf(bl, ledNode)))
        assertEquals(bl, BacklightOffPolicy.selectNode(listOf(bl, bl2)))
        assertNull(BacklightOffPolicy.selectNode(emptyList()))
    }

    @Test
    fun `skips unreadable nodes and anything that isn't a backlight brightness file`() {
        val unreadableLed = BacklightNode(led, null, 255)
        val bl = BacklightNode("/sys/class/backlight/panel0/brightness", 80, 100)
        assertEquals(bl, BacklightOffPolicy.selectNode(listOf(unreadableLed, bl)))
        // An unexpanded glob (no backlight-class devices) or other paths never match.
        assertNull(BacklightOffPolicy.selectNode(listOf(BacklightNode(BacklightOffPolicy.BACKLIGHT_CLASS_GLOB, 1, 1))))
        assertNull(BacklightOffPolicy.selectNode(listOf(BacklightNode("/sys/class/leds/red/brightness", 1, 255))))
    }

    // --- restore value ----------------------------------------------------------------------

    @Test
    fun `restores the value read before sleeping, or max_brightness when it was 0 or unreadable`() {
        assertEquals(10, BacklightOffPolicy.restoreValue(10, 255))
        assertEquals(255, BacklightOffPolicy.restoreValue(0, 255))
        assertEquals(255, BacklightOffPolicy.restoreValue(null, 255))
        assertEquals(100, BacklightOffPolicy.restoreValue(300, 100))
        assertEquals(BacklightOffPolicy.DEFAULT_MAX_BRIGHTNESS, BacklightOffPolicy.restoreValue(null, null))
        assertEquals(BacklightOffPolicy.DEFAULT_MAX_BRIGHTNESS, BacklightOffPolicy.restoreValue(0, 0))
    }

    // --- turn off and restore ---------------------------------------------------------------

    @Test
    fun `turns the backlight off and restores the old value on wake`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val store = FakeStore()
        val b = blanker(io, store)

        assertTrue(b.turnOff())
        assertEquals(0, io.nodes[led])
        assertEquals(10, store.value, "restore value kept on disk while dark")

        assertTrue(b.restore())
        assertEquals(10, io.nodes[led])
        assertNull(store.value)
        assertFalse(b.isHoldingOff)
    }

    @Test
    fun `restore never overrides a value Android wrote in the meantime`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val b = blanker(io)
        assertTrue(b.turnOff())
        io.nodes[led] = 255 // Android re-applied its own brightness
        assertTrue(b.restore())
        assertEquals(255, io.nodes[led])
    }

    @Test
    fun `restore does nothing when the backlight was never turned off`() {
        val io = FakeIo()
        assertFalse(blanker(io).restore())
        assertTrue(io.calls.isEmpty())
    }

    @Test
    fun `finds the node once per process`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val b = blanker(io)
        repeat(3) {
            b.turnOff()
            b.restore()
        }
        assertEquals(1, io.calls.count { it == "list" })
    }

    // --- fallback ---------------------------------------------------------------------------

    @Test
    fun `no root falls back to the dimmed screen and logs once`() {
        val io = FakeIo().apply { rootWorks = false }
        val b = blanker(io)
        assertFalse(b.turnOff())
        assertFalse(b.unavailable, "one failure may be a slow su")
        assertFalse(b.turnOff())
        assertTrue(b.unavailable)
        val callsWhenGivenUp = io.rootCalls
        assertFalse(b.turnOff())
        assertEquals(callsWhenGivenUp, io.rootCalls, "no more su once given up")
        assertEquals(2, logs.size, "one line for the failure, one for giving up")
    }

    @Test
    fun `no backlight node skips the feature for the process`() {
        val io = FakeIo(mutableMapOf())
        val store = FakeStore()
        val b = blanker(io, store)
        assertFalse(b.turnOff())
        assertTrue(b.unavailable)
        assertNull(store.value)
        assertFalse(b.turnOff())
        assertEquals(1, io.rootCalls)
        assertEquals(1, logs.size)
    }

    @Test
    fun `a driver that ignores 0 falls back and isn't retried`() {
        val io = FakeIo(mutableMapOf(led to 10)).apply { floor = 10 }
        val store = FakeStore()
        val b = blanker(io, store)
        assertFalse(b.turnOff())
        assertTrue(b.unavailable)
        assertFalse(b.isHoldingOff)
        assertNull(store.value)
        assertEquals(10, io.nodes[led])
    }

    @Test
    fun `a failed restore keeps the marker so the next start retries`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val store = FakeStore()
        val b = blanker(io, store)
        assertTrue(b.turnOff())
        io.rootWorks = false
        b.restore()
        assertEquals(10, store.value)
    }

    // --- re-assert while asleep -------------------------------------------------------------

    @Test
    fun `re-asserts 0 only while still asleep`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val b = blanker(io)
        assertTrue(b.turnOff())

        io.nodes[led] = 10 // Android rewrote it
        assertTrue(b.recheck(stillAsleep = true))
        assertEquals(0, io.nodes[led])

        io.nodes[led] = 10
        assertFalse(b.recheck(stillAsleep = false))
        assertEquals(10, io.nodes[led])

        b.restore()
        io.nodes[led] = 10
        assertFalse(b.recheck(stillAsleep = true), "not holding the backlight any more")
        assertEquals(10, io.nodes[led])
    }

    @Test
    fun `with a readable node, a check that finds 0 needs no root`() {
        val io = FakeIo(mutableMapOf(led to 10)).apply { directWorks = true }
        val b = blanker(io)
        assertTrue(b.turnOff())
        val before = io.rootCalls
        assertFalse(b.recheck(stillAsleep = true))
        assertEquals(before, io.rootCalls)
        assertEquals(true, b.directReadable)
    }

    @Test
    fun `re-check backs off when only root can read the node`() {
        val direct = (0..10).map { BacklightOffPolicy.recheckDelayMs(it, directReadable = true) }.toSet()
        assertEquals(setOf(BacklightOffPolicy.DIRECT_RECHECK_MS), direct)
        val root = (0..10).map { BacklightOffPolicy.recheckDelayMs(it, directReadable = false) }
        assertEquals(root.sorted(), root, "never speeds up")
        assertEquals(300_000L, root.last())
        assertEquals(root, (0..10).map { BacklightOffPolicy.recheckDelayMs(it, directReadable = null) })
    }

    // --- restore on start -------------------------------------------------------------------

    @Test
    fun `on start, restores a backlight a killed kiosk left at 0`() {
        val io = FakeIo(mutableMapOf(led to 0))
        val store = FakeStore(10) // written by the previous process before it went dark
        val b = blanker(io, store)
        assertTrue(b.restoreIfLeftDark(asleep = false))
        assertEquals(10, io.nodes[led])
        assertNull(store.value)
    }

    @Test
    fun `on start, a leftover marker with a lit screen just clears the marker`() {
        val io = FakeIo(mutableMapOf(led to 255))
        val store = FakeStore(10)
        assertTrue(blanker(io, store).restoreIfLeftDark(asleep = false))
        assertEquals(255, io.nodes[led])
        assertNull(store.value)
    }

    @Test
    fun `on start, nothing pending means no root call`() {
        val io = FakeIo(mutableMapOf(led to 255))
        assertFalse(blanker(io).restoreIfLeftDark(asleep = false))
        assertTrue(io.calls.isEmpty())
    }

    @Test
    fun `on start, a dark node seen without root is restored to max even without a marker`() {
        val io = FakeIo(mutableMapOf(led to 10)).apply { directWorks = true }
        val store = FakeStore()
        val b = blanker(io, store)
        assertTrue(b.turnOff())
        b.restore()
        io.nodes[led] = 0 // left dark by something else; no marker this time
        assertNull(store.value)
        assertTrue(b.restoreIfLeftDark(asleep = false))
        assertEquals(255, io.nodes[led])
    }

    @Test
    fun `never restores while asleep`() {
        val io = FakeIo(mutableMapOf(led to 0))
        val store = FakeStore(10)
        assertFalse(blanker(io, store).restoreIfLeftDark(asleep = true))
        assertEquals(0, io.nodes[led])
        assertEquals(10, store.value)
        assertTrue(io.calls.isEmpty())
    }

    @Test
    fun `awake but still holding the backlight off restores it`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val b = blanker(io)
        assertTrue(b.turnOff())
        assertTrue(b.restoreIfLeftDark(asleep = false))
        assertEquals(10, io.nodes[led])
        assertFalse(b.isHoldingOff)
    }
}
