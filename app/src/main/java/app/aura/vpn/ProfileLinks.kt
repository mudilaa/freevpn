package app.aura.vpn

import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

data class ServerProfile(
    val name: String,
    val protocol: String,
    val transport: String,
    val server: String,
    val port: Int,
    val outbound: JSONObject,
    val source: String
)

object ProfileLinks {
    fun parse(link: String): ServerProfile {
        require(link.length <= 16_384) { "Ссылка слишком длинная" }
        val trimmed = link.trim()
        val scheme = trimmed.substringBefore("://", "").lowercase()
        return when (scheme) {
            "vless" -> parseUri(trimmed, scheme)
            "vmess" -> parseVmess(trimmed)
            "trojan", "hysteria2", "hy2", "ss" -> parseUri(trimmed, scheme)
            else -> throw IllegalArgumentException("Поддерживаются VLESS, VMess, Trojan, Shadowsocks и Hysteria2")
        }
    }

    private fun parseUri(link: String, scheme: String): ServerProfile {
        val uri = try {
            Uri.parse(link)
        } catch (_: Exception) {
            throw IllegalArgumentException("Некорректная ссылка")
        }
        val host = uri.host?.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("В ссылке не указан сервер")
        val port = uri.port.takeIf { it in 1..65535 }
            ?: throw IllegalArgumentException("В ссылке указан неверный порт")
        val query = queryMap(uri.encodedQuery)
        val name = safeName(decode(uri.encodedFragment.orEmpty()), "$scheme · $host")
        val transportType = query["type"].orEmpty().ifBlank { "tcp" }
        val outbound = JSONObject()
            .put("tag", "proxy")
            .put("server", host)
            .put("server_port", port)

        when (scheme) {
            "vless" -> {
                val uuid = uri.encodedUserInfo?.takeIf(String::isNotBlank)
                    ?: throw IllegalArgumentException("В VLESS-ссылке не указан UUID")
                outbound.put("type", "vless").put("uuid", decode(uuid))
                query["flow"]?.takeIf(String::isNotBlank)?.let { outbound.put("flow", it) }
                outbound.put("packet_encoding", "xudp")
                addTls(outbound, query)
                addTransport(outbound, transportType, query)
            }
            "trojan" -> {
                val password = uri.encodedUserInfo?.takeIf(String::isNotBlank)
                    ?: throw IllegalArgumentException("В Trojan-ссылке не указан пароль")
                outbound.put("type", "trojan").put("password", decode(password))
                addTls(outbound, query, defaultEnabled = true)
                addTransport(outbound, transportType, query)
            }
            "hysteria2", "hy2" -> {
                val password = uri.encodedUserInfo?.substringAfter(':', uri.encodedUserInfo.orEmpty())
                    ?.takeIf(String::isNotBlank)
                    ?: throw IllegalArgumentException("В Hysteria2-ссылке не указан пароль")
                outbound.put("type", "hysteria2").put("password", decode(password))
                addTls(outbound, query, defaultEnabled = true)
                query["obfs"]?.let { obfs ->
                    outbound.put("obfs", JSONObject()
                        .put("type", obfs)
                        .put("password", query["obfs-password"].orEmpty()))
                }
                query["upmbps"]?.toIntOrNull()?.let { outbound.put("up_mbps", it) }
                query["downmbps"]?.toIntOrNull()?.let { outbound.put("down_mbps", it) }
            }
            "ss" -> {
                require(query["plugin"].isNullOrBlank()) {
                    "Shadowsocks-плагины пока не поддерживаются"
                }
                addShadowsocks(outbound, uri, host, port)
            }
        }

        return ServerProfile(
            name = safeName(name, "VMess · $host"),
            protocol = when (scheme) {
                "ss" -> "Shadowsocks"
                "hy2" -> "Hysteria2"
                else -> scheme.replaceFirstChar(Char::uppercase)
            },
            transport = if (scheme == "hysteria2" || scheme == "hy2") "QUIC" else transportType.uppercase(),
            server = host,
            port = port,
            outbound = outbound,
            source = link
        )
    }

    private fun parseVmess(link: String): ServerProfile {
        val payload = link.substringAfter("://", "").substringBefore('#')
        val decoded = try {
            String(Base64.decode(payload, Base64.DEFAULT), StandardCharsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Некорректная VMess-ссылка")
        }
        val data = try {
            JSONObject(decoded)
        } catch (_: Exception) {
            throw IllegalArgumentException("VMess-ссылка должна содержать JSON-профиль")
        }
        val host = data.optString("add").takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("В VMess-ссылке не указан сервер")
        val port = data.optString("port").toIntOrNull()?.takeIf { it in 1..65535 }
            ?: throw IllegalArgumentException("В VMess-ссылке указан неверный порт")
        val uuid = data.optString("id").takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("В VMess-ссылке не указан UUID")
        val transport = data.optString("net", "tcp").ifBlank { "tcp" }.let {
            if (it == "h2") "http" else it
        }
        val outbound = JSONObject()
            .put("type", "vmess")
            .put("tag", "proxy")
            .put("server", host)
            .put("server_port", port)
            .put("uuid", uuid)
            .put("security", data.optString("scy", "auto"))
            .put("alter_id", data.optString("aid", "0").toIntOrNull() ?: 0)
            .put("packet_encoding", "xudp")
        val tlsQuery = mapOf(
            "security" to if (data.optString("tls").equals("tls", true)) "tls" else "",
            "sni" to data.optString("sni"),
            "fp" to data.optString("fp")
        )
        addTls(outbound, tlsQuery)
        val transportQuery = mapOf(
            "path" to data.optString("path"),
            "host" to data.optString("host"),
            "serviceName" to data.optString("path")
        )
        addTransport(outbound, transport, transportQuery)
        val fragment = link.substringAfter('#', "").takeIf(String::isNotBlank)
        return ServerProfile(
            name = fragment?.let(::decode)?.ifBlank { null } ?: data.optString("ps").ifBlank { "VMess · $host" },
            protocol = "VMess",
            transport = transport.uppercase(),
            server = host,
            port = port,
            outbound = outbound,
            source = link
        )
    }

    private fun addShadowsocks(outbound: JSONObject, uri: Uri, host: String, port: Int) {
        val encodedUserInfo = uri.encodedUserInfo.orEmpty()
        val userInfo = decode(encodedUserInfo)
        val credentials = if (userInfo.contains(':')) {
            userInfo
        } else {
            try {
                String(Base64.decode(userInfo, Base64.DEFAULT), StandardCharsets.UTF_8)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("Некорректная Shadowsocks-ссылка")
            }
        }
        val method = credentials.substringBefore(':')
        val password = credentials.substringAfter(':', "")
        require(method.isNotBlank() && password.isNotBlank()) {
            "В Shadowsocks-ссылке не указаны метод шифрования и пароль"
        }
        outbound.put("type", "shadowsocks")
            .put("method", method)
            .put("password", password)
    }

    private fun addTls(
        outbound: JSONObject,
        query: Map<String, String>,
        defaultEnabled: Boolean = false
    ) {
        val security = query["security"].orEmpty()
        val enabled = defaultEnabled || security == "tls" || security == "reality" ||
            query["tls"] == "1"
        if (!enabled) return

        val tls = JSONObject()
            .put("enabled", true)
            .put("server_name", query["sni"].orEmpty().ifBlank { query["servername"].orEmpty() })
        query["alpn"]?.takeIf(String::isNotBlank)?.let { alpn ->
            tls.put("alpn", org.json.JSONArray(alpn.split(',')))
        }
        query["fp"]?.takeIf(String::isNotBlank)?.let { fingerprint ->
            tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", fingerprint))
        }
        if (security == "reality") {
            val publicKey = query["pbk"].orEmpty()
            require(publicKey.isNotBlank()) { "В Reality-ссылке отсутствует pbk" }
            tls.put("reality", JSONObject()
                .put("enabled", true)
                .put("public_key", publicKey)
                .put("short_id", query["sid"].orEmpty()))
        }
        outbound.put("tls", tls)
    }

    private fun addTransport(outbound: JSONObject, type: String, query: Map<String, String>) {
        when (type.lowercase()) {
            "", "tcp" -> Unit
            "ws" -> {
                val headers = JSONObject()
                query["host"]?.takeIf(String::isNotBlank)?.let { headers.put("Host", it) }
                outbound.put("transport", JSONObject()
                    .put("type", "ws")
                    .put("path", query["path"].orEmpty().ifBlank { "/" })
                    .put("headers", headers))
            }
            "grpc" -> outbound.put("transport", JSONObject()
                .put("type", "grpc")
                .put("service_name", query["serviceName"].orEmpty()))
            "httpupgrade" -> outbound.put("transport", JSONObject()
                .put("type", "httpupgrade")
                .put("host", query["host"].orEmpty())
                .put("path", query["path"].orEmpty().ifBlank { "/" }))
            "http" -> outbound.put("transport", JSONObject()
                .put("type", "http")
                .put("host", org.json.JSONArray(listOf(query["host"].orEmpty()).filter(String::isNotBlank)))
                .put("path", query["path"].orEmpty().ifBlank { "/" }))
            else -> throw IllegalArgumentException("Транспорт $type не поддерживается")
        }
    }

    private fun queryMap(query: String?): Map<String, String> {
        if (query.isNullOrBlank()) return emptyMap()
        return query.split('&').associate { entry ->
            val key = decode(entry.substringBefore('='))
            key to decode(entry.substringAfter('=', ""))
        }
    }

    private fun decode(value: String): String =
        URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8)

    private fun safeName(value: String, fallback: String): String =
        value.replace(Regex("""[\p{Cntrl}<>\"'&]"""), "").trim().take(80).ifBlank { fallback }
}
