package net.pangolin.Pangolin.drop

import net.pangolin.Pangolin.util.LauncherResource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DropDiscoveryTest {
    private fun resource(
        name: String = "drop",
        type: String = "site",
        url: String? = "https://drop.example.com/",
        enabled: Boolean = true,
        mode: String = "http",
        copy: String = "",
    ) = LauncherResource(
        launcherResourceKey = "k", resourceType = type, resourceId = 1, niceId = "n", name = name,
        accessUrl = url, enabled = enabled, mode = mode, accessCopyValue = copy,
    )

    @Test
    fun findsTheDropResource() {
        assertEquals("https://drop.example.com", DropModel.baseFromResource(resource()))
        assertEquals("https://drop.example.com", DropModel.baseFromResource(resource(name = " Drop ")))
        assertEquals("http://h:8080/files", DropModel.baseFromResource(resource(url = "http://h:8080/files/")))
    }

    @Test
    fun olderServersGiveOnlyTheDomain() {
        assertEquals("https://drop.example.com", DropModel.baseFromResource(resource(url = null, copy = "drop.example.com")))
        assertNull(DropModel.baseFromResource(resource(url = null, copy = "10.0.0.1/24", mode = "cidr")))
    }

    @Test
    fun skipsOthers() {
        assertNull(DropModel.baseFromResource(resource(name = "dropbox")))
        assertNull(DropModel.baseFromResource(resource(type = "public")))
        assertNull(DropModel.baseFromResource(resource(enabled = false)))
        assertNull(DropModel.baseFromResource(resource(url = "ssh://drop")))
    }
}
