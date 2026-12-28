package boxer.fpv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PcFinderTest {
    @Test fun `address in any form`() {
        for (input in listOf("192.168.0.197", " 192.168.0.197 ", "192.168.0.197:3443", "https://192.168.0.197:3443", "https://192.168.0.197:3443/")) {
            assertEquals("192.168.0.197", hostFrom(input))
        }
    }
    @Test fun `blank means find the PC`() { assertNull(hostFrom("")); assertNull(hostFrom("  ")) }
}
