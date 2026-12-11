package app.aura.vpn

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

data class StoredProfile(val id: Long, val profile: ServerProfile)

class ProfileStore(context: Context) {
    private val preferences = context.getSharedPreferences("aura-profiles", Context.MODE_PRIVATE)
    private val ids = AtomicLong(preferences.getLong("next-id", 1L))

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
    fun addAll(servers: List<ServerProfile>): List<StoredProfile> {
        val raw = profiles()
        val sources = (0 until raw.length())
            .mapNotNull { raw.getJSONObject(it).optString("source").takeIf(String::isNotBlank) }
            .toMutableSet()
        val added = servers.mapNotNull { profile ->
            if (!sources.add(profile.source)) return@mapNotNull null
            val id = ids.getAndIncrement()
            raw.put(JSONObject()
                .put("id", id)
                .put("name", profile.name)
                .put("protocol", profile.protocol)
                .put("transport", profile.transport)
                .put("server", profile.server)
                .put("port", profile.port)
                .put("source", profile.source))
            StoredProfile(id, profile)
        }
        if (added.isNotEmpty()) {
            preferences.edit().putString("profiles", raw.toString()).putLong("next-id", ids.get()).apply()
        }
        return added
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

    private inline fun JSONArray.forEach(block: (JSONObject) -> Unit) {
        for (index in 0 until length()) block(getJSONObject(index))
    }
}
