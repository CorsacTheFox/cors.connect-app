package bypass.whitelist.tunnel

import java.net.URLDecoder

/** `qwdtt://connect?v=1&peer=host:port&pass=…&hashes=a,b&n=18`, issued by the panel per device. */
data class QwdttLink(val peer: String, val password: String, val hashes: List<String>, val workers: Int) {
    companion object {
        const val SCHEME = "qwdtt://"
        private const val DEFAULT_WORKERS = 18
        private val HASH = Regex("[A-Za-z0-9_-]+")
        private val PEER = Regex("[A-Za-z0-9.-]+:\\d{1,5}")

        fun parse(url: String): QwdttLink? {
            val trimmed = url.trim()
            if (!trimmed.startsWith(SCHEME, ignoreCase = true)) return null
            val query = trimmed.substringAfter('?', "")
            val params = query.split('&').mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) return@mapNotNull null
                val value = runCatching { URLDecoder.decode(part.substring(i + 1), "UTF-8") }.getOrNull()
                    ?: return@mapNotNull null
                part.substring(0, i) to value
            }.toMap()
            val peer = params["peer"]?.takeIf { PEER.matches(it) } ?: return null
            val pass = params["pass"]?.takeIf { it.isNotBlank() } ?: return null
            val hashes = params["hashes"].orEmpty().split(',').filter { HASH.matches(it) }
            if (hashes.isEmpty()) return null
            val workers = (params["n"]?.toIntOrNull() ?: DEFAULT_WORKERS).coerceIn(9, 54)
            return QwdttLink(peer, pass, hashes, workers)
        }
    }
}
