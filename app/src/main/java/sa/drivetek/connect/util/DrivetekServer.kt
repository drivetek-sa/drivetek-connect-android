package sa.drivetek.connect.util

/** Drivetek's server, built in where upstream has its hosted service. */
object DrivetekServer {
    const val HOSTNAME = "https://connect.aloqaili.xyz"

    /** The server's earlier names; its API still answers on them. */
    private val FORMER_HOSTNAMES = listOf(
        "https://p.aloqaili.xyz",
        "https://pangolin.aloqaili.xyz",
    )

    /** Whether [hostname] is Drivetek's server, under its current or an earlier name. */
    fun isDefault(hostname: String): Boolean {
        val h = hostname.trim().trim('/')
        return h.equals(HOSTNAME, ignoreCase = true) ||
            FORMER_HOSTNAMES.any { h.equals(it, ignoreCase = true) }
    }
}
