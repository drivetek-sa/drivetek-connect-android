package net.pangolin.Pangolin.util

/** Drivetek's server, built in where upstream has Pangolin Cloud. */
object DrivetekServer {
    const val HOSTNAME = "https://p.aloqaili.xyz"

    /** The server's earlier name; its API still answers there. */
    private const val FORMER_HOSTNAME = "https://pangolin.aloqaili.xyz"

    /** Whether [hostname] is Drivetek's server, under its current or earlier name. */
    fun isDefault(hostname: String): Boolean {
        val h = hostname.trim().trim('/')
        return h.equals(HOSTNAME, ignoreCase = true) || h.equals(FORMER_HOSTNAME, ignoreCase = true)
    }
}
