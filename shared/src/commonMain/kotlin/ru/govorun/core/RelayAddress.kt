package ru.govorun.core

/** An invitation can carry an HTTPS origin, with no credentials or path. */
fun relayOrigin(value: String): String {
    val origin = value.trim().trimEnd('/')
    val match = Regex("https://([A-Za-z0-9][A-Za-z0-9.-]{0,252})(?::([0-9]{1,5}))?").matchEntire(origin)
        ?: return ""
    val host = match.groupValues[1].lowercase()
    val port = match.groupValues[2]
    if ("." !in host || host.split('.').any { it.isEmpty() || it.startsWith('-') || it.endsWith('-') }) return ""
    if (port.isNotEmpty() && (port.toInt() !in 1..65535)) return ""
    return "https://$host" + if (port.isEmpty()) "" else ":$port"
}
