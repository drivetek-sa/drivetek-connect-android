package net.pangolin.Pangolin.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrivetekServerTest {
    @Test
    fun recognizesBothNames() {
        assertTrue(DrivetekServer.isDefault("https://p.aloqaili.xyz"))
        assertTrue(DrivetekServer.isDefault(" HTTPS://P.ALOQAILI.XYZ/ "))
        assertTrue(DrivetekServer.isDefault("https://pangolin.aloqaili.xyz"))
        assertFalse(DrivetekServer.isDefault("https://app.pangolin.net"))
        assertFalse(DrivetekServer.isDefault(""))
    }
}
