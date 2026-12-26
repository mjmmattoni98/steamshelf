package dev.steamshelf.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class SafeArtworkDnsTest {
    @Test
    fun `private and special addresses are rejected`() {
        assertFalse(SafeArtworkDns.isPublicAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(SafeArtworkDns.isPublicAddress(InetAddress.getByName("10.0.0.1")))
        assertFalse(SafeArtworkDns.isPublicAddress(InetAddress.getByName("192.168.1.8")))
        assertFalse(SafeArtworkDns.isPublicAddress(InetAddress.getByName("169.254.1.1")))
        assertFalse(SafeArtworkDns.isPublicAddress(InetAddress.getByName("100.64.0.1")))
        assertFalse(SafeArtworkDns.isPublicAddress(InetAddress.getByName("::1")))
        assertTrue(SafeArtworkDns.isPublicAddress(InetAddress.getByName("1.1.1.1")))
    }
}
