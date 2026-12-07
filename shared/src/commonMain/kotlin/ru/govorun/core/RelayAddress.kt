package ru.govorun.core

fun defaultServer() = "https://caid.ru/govorun/app/server.php"

// Optional pin is a SHA-256 digest of a local server's DER certificate.
// It is never part of the HTTP request. Bare https origins retain the v1 Node protocol.
fun relayOrigin(value: String): String {
    val m = Regex("""https://([A-Za-z0-9.-]{1,253})(?::([0-9]{1,5}))?((?:/[a-zA-Z0-9_-]+)*/[a-zA-Z0-9_-]+\.php)?(?:#sha256=([a-fA-F0-9]{64}))?""")
        .matchEntire(value.trim().trimEnd('/')) ?: return ""
    val (raw,port,path,pin) = m.destructured
    val host = raw.lowercase()
    if ("." !in host || host.split('.').any { it.length !in 1..63 || it.startsWith('-') || it.endsWith('-') }) return ""
    if (port.isNotEmpty() && port.toInt() !in 1..65535) return ""
    if (pin.isNotEmpty() && path.isEmpty()) return ""
    return "https://$host" + (if (port.isEmpty()) "" else ":$port") + path +
        if (pin.isEmpty()) "" else "#sha256=" + pin.lowercase()
}

fun serverInvite(value: String): String = relayOrigin(value.trim().removePrefix("govorun://server/").replace("%23","#"))

fun currentProtocol(server: String) = server.substringBefore('#').endsWith(".php")
