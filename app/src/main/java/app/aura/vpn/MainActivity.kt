package app.aura.vpn

import android.app.Activity
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.net.VpnService
import android.os.Bundle
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private val profileStore by lazy { ProfileStore(this) }
    private val subscriptionExecutor = Executors.newSingleThreadExecutor()
    private var connectAfterConsent = false
    private var pendingProfileId = -1L
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            when (intent?.action) {
                AuraVpnService.ACTION_STATE -> sendState(
                    intent.getBooleanExtra(AuraVpnService.EXTRA_CONNECTED, false),
                    intent.getStringExtra(AuraVpnService.EXTRA_ERROR)
                )
                AuraVpnService.ACTION_PING_RESULT -> sendPingResult(intent)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                    !url.startsWith("file:///android_asset/") && !url.startsWith("https://fonts.googleapis.com/")

                override fun onPageFinished(view: WebView, url: String) {
                    if (!url.startsWith("file:///android_asset/")) return
                    val stored = profileStore.json().toString()
                    view.evaluateJavascript(
                        "window.loadAuraServers && window.loadAuraServers($stored);" +
                            "window.onAuraVpnState && window.onAuraVpnState({connected:${AuraVpnService.connected}});",
                        null
                    )
                }
            }
            addJavascriptInterface(VpnBridge(), "AndroidVpn")
            loadUrl("file:///android_asset/aura2.html")
        }
        setContentView(webView)
        val filter = IntentFilter().apply {
            addAction(AuraVpnService.ACTION_STATE)
            addAction(AuraVpnService.ACTION_PING_RESULT)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(stateReceiver, filter)
        }
        refreshSubscriptions(force = false)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_VPN) return
        if (resultCode == RESULT_OK && connectAfterConsent) {
            AuraVpnService.connect(this, pendingProfileId)
        } else {
            sendState(false, "Разрешение VPN не предоставлено")
        }
        connectAfterConsent = false
    }

    override fun onDestroy() {
        subscriptionExecutor.shutdown()
        unregisterReceiver(stateReceiver)
        webView.removeJavascriptInterface("AndroidVpn")
        webView.destroy()
        super.onDestroy()
    }

    private fun sendState(connected: Boolean, error: String?) {
        val payload = JSONObject()
            .put("connected", connected)
            .put("error", error ?: JSONObject.NULL)
        webView.post {
            webView.evaluateJavascript("window.onAuraVpnState(${payload});", null)
        }
    }

    private fun sendPingResult(intent: Intent) {
        val payload = JSONObject()
            .put("requestId", intent.getIntExtra(AuraVpnService.EXTRA_PING_REQUEST_ID, -1))
            .put("profileId", intent.getLongExtra(AuraVpnService.EXTRA_PROFILE_ID, -1))
            .put("latencyMs", intent.getLongExtra(AuraVpnService.EXTRA_PING_MS, -1))
            .put("error", intent.getStringExtra(AuraVpnService.EXTRA_PING_ERROR))
        webView.post {
            webView.evaluateJavascript(
                "window.onAuraPingResult && window.onAuraPingResult($payload);",
                null
            )
        }
    }

    private fun refreshSubscriptions(force: Boolean) {
        subscriptionExecutor.execute {
            val store = profileStore
            val due = if (force) {
                store.allSubscriptions()
            } else {
                store.subscriptionsDue(
                    System.currentTimeMillis(),
                    SUBSCRIPTION_REFRESH_INTERVAL_MS
                )
            }
            if (due.isEmpty() && !force) return@execute

            var refreshed = 0
            var failed = 0
            due.forEach { subscription ->
                store.markSubscriptionAttempted(subscription.id, System.currentTimeMillis())
                try {
                    store.replaceSubscription(
                        subscription.url,
                        SubscriptionImporter.fetch(subscription.url)
                    )
                    refreshed++
                } catch (e: Exception) {
                    Log.e("AuraVpn", "Failed to refresh subscription ${subscription.id}", e)
                    failed++
                }
            }

            val result = JSONObject()
                .put("refreshed", refreshed)
                .put("failed", failed)
                .put("total", due.size)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    val stored = store.json()
                    webView.evaluateJavascript(
                        "window.loadAuraServers && window.loadAuraServers($stored);" +
                            "window.onAuraSubscriptionRefreshResult && window.onAuraSubscriptionRefreshResult($result);",
                        null
                    )
                }
            }
        }
    }

    inner class VpnBridge {
        @JavascriptInterface
        fun addServer(link: String): String {
            return try {
                val profile = ProfileLinks.parse(link)
                val id = profileStore.add(profile)
                JSONObject()
                    .put("id", id)
                    .put("name", profile.name)
                    .put("protocol", profile.protocol)
                    .put("transport", profile.transport)
                    .toString()
            } catch (e: IllegalArgumentException) {
                JSONObject().put("error", e.message ?: "Некорректная ссылка").toString()
            }
        }

        @JavascriptInterface
        fun importSubscription(url: String, requestId: Int) {
            subscriptionExecutor.execute {
                val result = JSONObject().put("requestId", requestId)
                try {
                    val store = profileStore
                    val imported = store.replaceSubscription(url, SubscriptionImporter.fetch(url))
                    val profiles = org.json.JSONArray()
                    imported.forEach { stored ->
                        profiles.put(JSONObject()
                            .put("id", stored.id)
                            .put("name", stored.profile.name)
                            .put("protocol", stored.profile.protocol)
                            .put("transport", stored.profile.transport))
                    }
                    result.put("profiles", profiles)
                } catch (e: IllegalArgumentException) {
                    result.put("error", e.message ?: "Некорректная ссылка подписки")
                } catch (e: IOException) {
                    result.put("error", e.message ?: "Не удалось загрузить подписку")
                } catch (e: Exception) {
                    Log.e("AuraVpn", "Failed to import subscription", e)
                    result.put("error", "Не удалось обработать подписку")
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        webView.evaluateJavascript(
                            "window.onAuraSubscriptionImported && window.onAuraSubscriptionImported($result);",
                            null
                        )
                    }
                }
            }
        }

        @JavascriptInterface
        fun removeServer(id: Long) {
            profileStore.remove(id)
        }

        @JavascriptInterface
        fun connect(id: Long) {
            pendingProfileId = id
            val result = VpnService.prepare(this@MainActivity)
            if (result != null) {
                connectAfterConsent = true
                startActivityForResult(result, REQUEST_VPN)
            } else {
                AuraVpnService.connect(this@MainActivity, id)
            }
        }

        @JavascriptInterface
        fun disconnect() {
            AuraVpnService.disconnect(this@MainActivity)
            sendState(false, null)
        }

        @JavascriptInterface
        fun pingServer(id: Long, requestId: Int) {
            AuraVpnService.ping(this@MainActivity, id, requestId)
        }

        @JavascriptInterface
        fun refreshSubscriptions() {
            this@MainActivity.refreshSubscriptions(force = true)
        }

        @JavascriptInterface
        fun getServers(): String = profileStore.json().toString()

        @JavascriptInterface
        fun isConnected(): Boolean = AuraVpnService.connected
    }

    companion object {
        private const val REQUEST_VPN = 7104
        private const val SUBSCRIPTION_REFRESH_INTERVAL_MS = 24 * 60 * 60 * 1000L
    }
}
