package app.aura.vpn

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection

object SubscriptionImporter {
    private const val MAX_URL_LENGTH = 4096
    private const val MAX_RESPONSE_BYTES = 1_048_576
    private const val MAX_REDIRECTS = 5
    private const val MAX_PROFILES = 300
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000
    private val supportedSchemes = setOf("vless", "vmess", "trojan", "ss", "hysteria2", "hy2")
    private val subscriptionUserAgents = listOf("Happ", "V2RayTun", "v2rayNG")

    @Throws(IOException::class, IllegalArgumentException::class)
    fun fetch(url: String): List<ServerProfile> {
        require(url.length <= MAX_URL_LENGTH) { "Ссылка подписки слишком длинная" }
        val parsedUrl = try {
            URI(url.trim())
        } catch (_: Exception) {
            throw IllegalArgumentException("Некорректный адрес подписки")
        }
        val subscriptionUrl = validateUrl(parsedUrl)
        val body = subscriptionUserAgents
            .asSequence()
            .map { userAgent -> readSubscription(subscriptionUrl, userAgent) }
            .firstOrNull { !isDeviceUnsupported(it) }
            ?: throw IllegalArgumentException(
                "Сервис отклонил приложение как неподдерживаемое устройство"
            )
        val payload = decodePayload(body)
        val profiles = payload.lineSequence()
            .map { it.trim().removePrefix("\uFEFF") }
            .filter { line ->
                val scheme = line.substringBefore("://", "").lowercase()
                scheme in supportedSchemes
            }
            .mapNotNull { line ->
                try {
                    ProfileLinks.parse(line)
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
            .take(MAX_PROFILES + 1)
            .toList()

        require(profiles.size <= MAX_PROFILES) {
            "В подписке слишком много серверов (максимум $MAX_PROFILES)"
        }
        require(profiles.isNotEmpty()) {
            "В подписке не найдено поддерживаемых конфигураций"
        }
        return profiles
    }

    private fun readSubscription(initialUrl: URI, userAgent: String): String {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS + 1) { redirect ->
            val connection = URL(currentUrl.toString()).openConnection() as HttpsURLConnection
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "text/plain, application/octet-stream")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("User-Agent", userAgent)
            try {
                when (val status = connection.responseCode) {
                    HttpsURLConnection.HTTP_OK -> return readBody(connection)
                    in 300..399 -> {
                        require(redirect < MAX_REDIRECTS) {
                            "Слишком много перенаправлений при загрузке подписки"
                        }
                        val location = connection.getHeaderField("Location")
                            ?: throw IOException("Сервер подписки вернул перенаправление без адреса")
                        currentUrl = validateUrl(currentUrl.resolve(location))
                    }
                    else -> {
                        val errorBody = connection.errorStream?.use(::readStream).orEmpty()
                        if (isDeviceUnsupported(errorBody)) return errorBody
                        throw IOException("Сервер подписки ответил кодом $status")
                    }
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("Не удалось загрузить подписку")
    }

    private fun readBody(connection: HttpsURLConnection): String {
        return connection.inputStream.use(::readStream)
    }

    private fun readStream(input: java.io.InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= MAX_RESPONSE_BYTES) {
                "Ответ подписки превышает допустимый размер"
            }
            output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun isDeviceUnsupported(body: String): Boolean {
        val normalized = body.lowercase()
        return (normalized.contains("device") &&
            (normalized.contains("not supported") || normalized.contains("unsupported"))) ||
            normalized.contains("устройство не поддерживается")
    }

    private fun decodePayload(body: String): String {
        val text = body.trim()
        if (hasSupportedLinks(text)) return text

        val decoded = try {
            val compact = text.filterNot { it.isWhitespace() }
            val bytes = try {
                Base64.decode(compact, Base64.DEFAULT)
            } catch (_: IllegalArgumentException) {
                Base64.decode(compact, Base64.URL_SAFE or Base64.NO_WRAP)
            }
            String(bytes, Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return text
        }
        return if (hasSupportedLinks(decoded)) decoded else text
    }

    private fun hasSupportedLinks(text: String): Boolean =
        text.lineSequence().any { line ->
            line.trim().removePrefix("\uFEFF")
                .substringBefore("://", "").lowercase() in supportedSchemes
        }

    private fun validateUrl(url: URI): URI {
        require(url.scheme.equals("https", ignoreCase = true)) {
            "Подписки принимаются только по HTTPS"
        }
        require(!url.host.isNullOrBlank() && url.rawUserInfo == null) {
            "Некорректный адрес подписки"
        }
        return url
    }
}
