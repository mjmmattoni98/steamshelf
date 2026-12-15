package dev.steamshelf.server

import io.ktor.util.cio.ChannelWriteException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.channels.ClosedChannelException

class EventDisconnectTest {
    @Test
    fun `closed event streams can surface through several nested write failures`() {
        val brokenPipe = ChannelWriteException(exception = IOException("write failed", IOException("Broken pipe")))
        assertTrue(isEventDisconnect("/events", brokenPipe))
        assertTrue(isEventDisconnect("/events", ChannelWriteException(exception = ClosedChannelException())))
        assertTrue(isEventDisconnect("/events", ChannelWriteException(exception = IOException("Connection reset by peer"))))
    }

    @Test
    fun `unrelated failures stay visible`() {
        val brokenPipe = IOException("Broken pipe")
        assertFalse(isEventDisconnect("/media", ChannelWriteException(exception = brokenPipe)))
        assertFalse(isEventDisconnect("/events", brokenPipe))
        assertFalse(isEventDisconnect("/events", ChannelWriteException(exception = IOException("disk error"))))
    }
}
