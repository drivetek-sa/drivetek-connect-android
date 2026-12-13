package sa.drivetek.connect.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrivetekServerTest {
    @Test
    fun recognizesTheServer() {
        assertTrue(DrivetekServer.isDefault("https://p.aloqaili.xyz"))
        assertTrue(DrivetekServer.isDefault(" HTTPS://P.ALOQAILI.XYZ/ "))
        assertFalse(DrivetekServer.isDefault("https://example.com"))
        assertFalse(DrivetekServer.isDefault(""))
    }
}
