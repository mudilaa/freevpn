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
    private val subscriptionExecutor = Executors.newSingleThreadExecutor()
    private var connectAfterConsent = false
    private var pendingProfileId = -1L
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action != AuraVpnService.ACTION_STATE) return
            sendState(
                intent.getBooleanExtra(AuraVpnService.EXTRA_CONNECTED, false),
                intent.getStringExtra(AuraVpnService.EXTRA_ERROR)
            )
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
                    val stored = ProfileStore(this@MainActivity).json().toString()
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
        val filter = IntentFilter(AuraVpnService.ACTION_STATE)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(stateReceiver, filter)
        }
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

    inner class VpnBridge {
        @JavascriptInterface
        fun addServer(link: String): String {
            return try {
                val profile = ProfileLinks.parse(link)
                val id = ProfileStore(this@MainActivity).add(profile)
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
                    val store = ProfileStore(this@MainActivity)
                    val imported = store.addAll(SubscriptionImporter.fetch(url))
                    if (imported.isEmpty()) {
                        throw IllegalArgumentException("Все серверы этой подписки уже добавлены")
                    }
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
            ProfileStore(this@MainActivity).remove(id)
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
        fun getServers(): String = ProfileStore(this@MainActivity).json().toString()

        @JavascriptInterface
        fun isConnected(): Boolean = AuraVpnService.connected
    }

    companion object {
        private const val REQUEST_VPN = 7104
    }
}
