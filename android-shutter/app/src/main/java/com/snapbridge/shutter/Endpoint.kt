package com.snapbridge.shutter

import java.util.Locale

/**
 * One Mac receiver address. IPv6 hosts are stored without brackets and
 * wrapped in brackets when used in a URL or displayed as IP:Port.
 */
data class Endpoint(val host: String, val port: Int) {
    val hostForUrl: String
        get() = if (host.contains(':')) "[$host]" else host

    val display: String
        get() = "$hostForUrl:$port"

    val uploadUrl: String
        get() = "http://$hostForUrl:$port/upload"

    val selectUrl: String
        get() = "http://$hostForUrl:$port/select"

    val pairUrl: String
        get() = "http://$hostForUrl:$port/pair"
}

/**
 * Parses "IP:Port", "[IPv6]:Port", or a pasted "http://IP:Port/..." value.
 * Returns null when the text is not usable.
 */
fun parseEndpoint(raw: String): Endpoint? {
    var text = raw.trim()
    if (text.isEmpty()) return null

    val lower = text.lowercase(Locale.US)
    if (lower.startsWith("http://")) {
        text = text.substring("http://".length)
    } else if (lower.startsWith("https://")) {
        text = text.substring("https://".length)
    }

    val slash = text.indexOf('/')
    if (slash >= 0) text = text.substring(0, slash)
    if (text.isEmpty()) return null

    val host: String
    val portText: String

    if (text.startsWith("[")) {
        val end = text.indexOf(']')
        if (end <= 1 || end + 1 >= text.length || text[end + 1] != ':') return null
        host = text.substring(1, end)
        portText = text.substring(end + 2)
    } else {
        val colon = text.lastIndexOf(':')
        if (colon <= 0 || text.indexOf(':') != colon) return null
        host = text.substring(0, colon)
        portText = text.substring(colon + 1)
    }

    if (host.isEmpty()) return null
    if (host.any { it.isWhitespace() || it == '/' || it == '@' || it == '?' || it == '#' }) return null

    if (host.contains(':')) {
        val validIpv6Characters = host.all {
            it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' || it == '.'
        }
        if (!validIpv6Characters) return null
    } else {
        val validHostCharacters = host.all { it.isLetterOrDigit() || it == '.' || it == '-' }
        if (!validHostCharacters) return null
    }

    if (portText.isEmpty() || portText.length > 5 || !portText.all { it.isDigit() }) return null
    val port = portText.toIntOrNull() ?: return null
    if (port !in 1..65535) return null

    return Endpoint(host, port)
}
