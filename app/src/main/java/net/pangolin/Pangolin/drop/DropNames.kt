package net.pangolin.Pangolin.drop

/**
 * Name rules shared with the desktop and Apple apps and pgdrop: inbox names, file names that are
 * safe to create, and free names that never overwrite.
 */
object DropNames {
    /**
     * A device name as an inbox name: lowercase, only `[a-z0-9._-]` (spaces become dashes), no
     * leading dot, at most 63 characters. Empty when nothing usable is left.
     */
    fun inboxName(raw: String): String {
        val out = StringBuilder()
        for (c in raw.trim().lowercase()) {
            when {
                c in 'a'..'z' || c in '0'..'9' || c == '.' || c == '_' || c == '-' -> out.append(c)
                c.isWhitespace() -> out.append('-')
            }
        }
        return out.toString().trimStart('.').take(63)
    }

    /** The inbox name for a device name, "device" when nothing usable is left. */
    fun defaultInbox(deviceName: String): String = inboxName(deviceName).ifEmpty { "device" }

    /**
     * A file's name as sent: no path separators or control characters (the server would make a
     * folder of "a/b"), and no leading dots, which the server hides (".env" is sent as "env").
     */
    fun outgoingName(name: String): String =
        name.map { c -> if (c < ' ' || c == '/' || c == '\\') '_' else c }.joinToString("")
            .trimStart('.').ifEmpty { "file" }

    private val windowsReserved = setOf("CON", "PRN", "AUX", "NUL") +
        (1..9).map { "COM$it" } + (1..9).map { "LPT$it" }

    /**
     * A name received from the server made safe to create: no path separators or control
     * characters, no leading dots, no name Windows refuses, at most 200 bytes.
     */
    fun safeFileName(name: String): String {
        var s = name.map { c -> if (c < ' ' || c in "/\\:*?\"<>|") '_' else c }.joinToString("")
        s = s.trim().trimStart('.').trimEnd('.', ' ')
        if (s.isEmpty()) return "file"
        if (s.substringBefore('.').trim().uppercase() in windowsReserved) s = "_$s"
        return truncate(s, 200)
    }

    /** [name] shortened to at most [max] UTF-8 bytes, keeping its extension. */
    fun truncate(name: String, max: Int): String {
        if (name.toByteArray().size <= max) return name
        val dot = name.lastIndexOf('.')
        var ext = if (dot > 0) name.substring(dot) else ""
        if (ext.toByteArray().size > max / 2) ext = ""
        var stem = name.substring(0, name.length - ext.length)
        val budget = max - ext.toByteArray().size
        while (stem.isNotEmpty() && stem.toByteArray().size > budget) {
            stem = stem.dropLast(1)
            // Don't leave half of a surrogate pair.
            if (stem.isNotEmpty() && Character.isHighSurrogate(stem.last())) stem = stem.dropLast(1)
        }
        return stem + ext
    }

    /**
     * [name], or "stem (N).ext" for the lowest N ≥ 2 that [taken] reports free. A name that is all
     * extension (".bashrc") counts as a stem, as pgdrop's Python does.
     */
    fun freeName(name: String, taken: (String) -> Boolean): String {
        val dot = name.lastIndexOf('.')
        val (stem, ext) = if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
        var candidate = name
        var n = 2
        while (taken(candidate)) {
            require(n <= 10_000) { "no free name for $name" }
            candidate = "$stem ($n)$ext"
            n++
        }
        return candidate
    }
}
