package sa.drivetek.connect.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrivetekServerTest {
    @Test
    fun recognizesTheServer() {
        assertTrue(DrivetekServer.isDefault("https://connect.aloqaili.xyz"))
        assertTrue(DrivetekServer.isDefault(" HTTPS://CONNECT.ALOQAILI.XYZ/ "))
        assertFalse(DrivetekServer.isDefault("https://example.com"))
        assertFalse(DrivetekServer.isDefault(""))
    }

    @Test
    fun recognizesTheServersEarlierNames() {
        assertTrue(DrivetekServer.isDefault("https://p.aloqaili.xyz"))
        assertTrue(DrivetekServer.isDefault(" HTTPS://P.ALOQAILI.XYZ/ "))
        assertTrue(DrivetekServer.isDefault("https://pangolin.aloqaili.xyz"))
    }
}
