package sa.drivetek.connect.util

/** Drivetek's server, built in where upstream has its hosted service. */
object DrivetekServer {
    const val HOSTNAME = "https://p.aloqaili.xyz"

    /** Whether [hostname] is Drivetek's server. */
    fun isDefault(hostname: String): Boolean =
        hostname.trim().trim('/').equals(HOSTNAME, ignoreCase = true)
}
