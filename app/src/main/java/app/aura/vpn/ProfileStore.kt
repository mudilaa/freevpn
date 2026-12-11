package app.aura.vpn

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

data class StoredProfile(val id: Long, val profile: ServerProfile)
data class StoredSubscription(val id: Long, val url: String, val lastAttemptAt: Long)

class ProfileStore(context: Context) {
    private val preferences = context.getSharedPreferences("aura-profiles", Context.MODE_PRIVATE)
    private val ids = AtomicLong(preferences.getLong("next-id", 1L))
    private val subscriptionIds = AtomicLong(preferences.getLong("next-subscription-id", 1L))

    @Synchronized
    fun add(profile: ServerProfile): Long {
        val id = ids.getAndIncrement()
        val raw = profiles()
        raw.put(JSONObject()
            .put("id", id)
            .put("name", profile.name)
            .put("protocol", profile.protocol)
            .put("transport", profile.transport)
            .put("server", profile.server)
            .put("port", profile.port)
            .put("source", profile.source))
        preferences.edit().putString("profiles", raw.toString()).putLong("next-id", ids.get()).apply()
        return id
    }

    @Synchronized
    fun replaceSubscription(url: String, servers: List<ServerProfile>): List<StoredProfile> {
        require(url.isNotBlank()) { "Ссылка подписки не указана" }
        require(servers.isNotEmpty()) { "Подписка не содержит серверов" }

        val savedSubscriptions = subscriptions()
        val existing = savedSubscriptions.firstOrNull { it.url == url }
        val subscriptionId = existing?.id ?: subscriptionIds.getAndIncrement()
        val retainedProfiles = JSONArray()
        profiles().forEach { item ->
            if (item.optLong("subscription-id", -1L) != subscriptionId) {
                retainedProfiles.put(item)
            }
        }
        val added = servers.distinctBy { it.source }.map { profile ->
            val id = ids.getAndIncrement()
            retainedProfiles.put(JSONObject()
                .put("id", id)
                .put("name", profile.name)
                .put("protocol", profile.protocol)
                .put("transport", profile.transport)
                .put("server", profile.server)
                .put("port", profile.port)
                .put("source", profile.source)
                .put("subscription-id", subscriptionId))
            StoredProfile(id, profile)
        }

        val now = System.currentTimeMillis()
        val updatedSubscriptions = JSONArray()
        savedSubscriptions.forEach { saved ->
            if (saved.id != subscriptionId) updatedSubscriptions.put(saved.toJson())
        }
        updatedSubscriptions.put(JSONObject()
            .put("id", subscriptionId)
            .put("url", url)
            .put("last-attempt", now))
        preferences.edit()
            .putString("profiles", retainedProfiles.toString())
            .putString("subscriptions", updatedSubscriptions.toString())
            .putLong("next-id", ids.get())
            .putLong("next-subscription-id", subscriptionIds.get())
            .apply()
        return added
    }

    @Synchronized
    fun subscriptionsDue(now: Long, refreshInterval: Long): List<StoredSubscription> =
        subscriptions().filter { now - it.lastAttemptAt >= refreshInterval }

    @Synchronized
    fun allSubscriptions(): List<StoredSubscription> = subscriptions()

    @Synchronized
    fun markSubscriptionAttempted(id: Long, attemptedAt: Long) {
        val updated = JSONArray()
        subscriptions().forEach { saved ->
            updated.put(if (saved.id == id) {
                saved.copy(lastAttemptAt = attemptedAt).toJson()
            } else {
                saved.toJson()
            })
        }
        preferences.edit().putString("subscriptions", updated.toString()).apply()
    }

    @Synchronized
    fun remove(id: Long) {
        val result = JSONArray()
        profiles().forEach { item ->
            if (item.optLong("id") != id) result.put(item)
        }
        preferences.edit().putString("profiles", result.toString()).apply()
    }

    fun get(id: Long): ServerProfile? {
        val source = profiles().let { list ->
            (0 until list.length()).asSequence()
                .map { list.getJSONObject(it) }
                .firstOrNull { it.optLong("id") == id }
                ?.optString("source")
        } ?: return null
        return ProfileLinks.parse(source)
    }

    fun json(): JSONArray {
        val result = JSONArray()
        profiles().forEach { item ->
            result.put(JSONObject()
                .put("id", item.optLong("id"))
                .put("name", item.optString("name"))
                .put("protocol", item.optString("protocol"))
                .put("transport", item.optString("transport"))
                .put("server", item.optString("server"))
                .put("port", item.optInt("port")))
        }
        return result
    }

    private fun profiles(): JSONArray = try {
        JSONArray(preferences.getString("profiles", "[]"))
    } catch (_: Exception) {
        JSONArray()
    }

    private fun subscriptions(): List<StoredSubscription> = try {
        val raw = JSONArray(preferences.getString("subscriptions", "[]"))
        (0 until raw.length()).map { index ->
            val item = raw.getJSONObject(index)
            StoredSubscription(
                id = item.getLong("id"),
                url = item.getString("url"),
                lastAttemptAt = item.optLong("last-attempt")
            )
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun StoredSubscription.toJson() = JSONObject()
        .put("id", id)
        .put("url", url)
        .put("last-attempt", lastAttemptAt)

    private inline fun JSONArray.forEach(block: (JSONObject) -> Unit) {
        for (index in 0 until length()) block(getJSONObject(index))
    }
}
