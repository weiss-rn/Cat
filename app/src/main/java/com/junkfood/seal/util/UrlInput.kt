package com.junkfood.seal.util

import java.net.IDN
import java.net.URI

/** Accept whitespace-separated HTTP(S) links, preserving order and rejecting partial batches. */
fun normalizeDownloadUrls(input: List<String>): List<String> {
    val urls =
        input.flatMap { it.trim().split(Regex("\\s+")) }.filter { it.isNotBlank() }.distinct()
    if (urls.isEmpty() || urls.any { !isDownloadUrl(it) }) return emptyList()
    return urls
}

private fun isDownloadUrl(value: String): Boolean =
    runCatching {
            val uri = URI(value)
            if (
                !uri.scheme.equals("http", ignoreCase = true) &&
                    !uri.scheme.equals("https", ignoreCase = true)
            ) {
                return@runCatching false
            }
            val parsed = uri.toURL()
            val host = uri.host ?: IDN.toASCII(parsed.host, IDN.USE_STD3_ASCII_RULES)
            host.isNotBlank() && (parsed.port == -1 || parsed.port in 0..65535)
        }
        .getOrDefault(false)
