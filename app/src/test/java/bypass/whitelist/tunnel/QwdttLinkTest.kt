package bypass.whitelist.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QwdttLinkTest {
    @Test fun parsesPanelLink() {
        val l = QwdttLink.parse("qwdtt://connect?v=1&peer=81.2.3.4%3A56003&pass=aB9&hashes=x_1%2Cy-2&n=18")!!
        assertEquals("81.2.3.4:56003", l.peer)
        assertEquals("aB9", l.password)
        assertEquals(listOf("x_1", "y-2"), l.hashes)
        assertEquals(18, l.workers)
    }

    @Test fun rejectsBrokenLinks() {
        assertNull(QwdttLink.parse("qwdtt://connect?peer=1.2.3.4%3A1&pass=a"))
        assertNull(QwdttLink.parse("qwdtt://connect?peer=bad&pass=a&hashes=x"))
        assertNull(QwdttLink.parse("qwdtt://connect?peer=1.2.3.4%3A1&pass=&hashes=x"))
        assertNull(QwdttLink.parse("https://vk.com/call/join/x"))
    }

    @Test fun platformIsDetected() {
        assertEquals(CallPlatform.QWDTT, CallPlatform.fromUrl("qwdtt://connect?peer=telemost:1&pass=a&hashes=x"))
        assertEquals(CallPlatform.VK, CallPlatform.fromUrl("https://vk.com/call/join/x"))
    }
}
