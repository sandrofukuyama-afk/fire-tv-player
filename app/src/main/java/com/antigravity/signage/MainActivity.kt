package com.antigravity.signage

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.*
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    companion object {
        // Lido pelo WatchdogService para saber se o player está na tela
        @Volatile
        var inForeground = false
        private var crashRecorderInstalled = false
    }

    private val TAG = "SignagePlayer"
    private var webView: WebView? = null
    private var pairingCodeText: TextView? = null
    private var statusText: TextView? = null
    private var progressBar: ProgressBar? = null

    private val SUPABASE_URL = "https://tbotzfqrpeufvqxtpjci.supabase.co"
    private val SUPABASE_KEY = "sb_publishable_PA03417QIfOz8FyoaHB36w_VTzRkbL2"
    private val BASE_PLAYER_URL = "https://digitalsignagepro.vercel.app/player/"

    // O banco expira o código em 10 minutos; trocamos antes disso para o código na tela sempre valer
    private val PAIRING_CODE_LIFETIME_MS = 9 * 60 * 1000L

    private val client = OkHttpClient()
    private val handler = Handler(Looper.getMainLooper())
    private var currentPairingCode: String? = null
    private var currentScreenId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(TAG, "App iniciado")

        installCrashRecorder()
        WatchdogService.start(this)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUI()

        // Depuração remota da WebView só em builds de teste
        val isDebuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        WebView.setWebContentsDebuggingEnabled(isDebuggable)

        val sharedPref = getPreferences(Context.MODE_PRIVATE)
        val screenId = sharedPref.getString("screenId", null)

        if (screenId != null) {
            startPlayer(screenId.trim())
        } else {
            showPairingScreen()
        }
    }

    // Guarda o motivo de um travamento do app para o player enviar ao painel no próximo início
    private fun installCrashRecorder() {
        if (crashRecorderInstalled) return
        crashRecorderInstalled = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                getSharedPreferences("diag", Context.MODE_PRIVATE).edit()
                    .putString("lastCrash", "${throwable.javaClass.name}: ${throwable.message}".take(300))
                    .putLong("lastCrashAt", System.currentTimeMillis())
                    .commit()
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao registrar travamento", e)
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        else -> "OTHER"
    }

    private fun showPairingScreen() {
        try {
            setContentView(R.layout.activity_pairing)
            pairingCodeText = findViewById(R.id.pairing_code_text)
            statusText = findViewById(R.id.status_text)
            progressBar = findViewById(R.id.pairing_progress)
            generateAndRegisterCode()
        } catch (e: Exception) {
            Log.e(TAG, "Erro layout", e)
        }
    }

    private fun generateAndRegisterCode() {
        // Cancela tentativas e consultas do código anterior
        handler.removeCallbacksAndMessages(null)

        val code = (100000..999999).random().toString()
        currentPairingCode = code
        pairingCodeText?.text = code
        statusText?.text = "Registrando código..."
        progressBar?.visibility = View.VISIBLE

        val json = JSONObject()
        json.put("code", code)

        val body = json.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url("$SUPABASE_URL/rest/v1/pairing_codes")
            .post(body)
            .addHeader("apikey", SUPABASE_KEY)
            .addHeader("Authorization", "Bearer $SUPABASE_KEY")
            .addHeader("Content-Type", "application/json")
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (code != currentPairingCode) return
                runOnUiThread { statusText?.text = "Erro de rede. Tentando..." }
                handler.postDelayed({ generateAndRegisterCode() }, 5000)
            }

            override fun onResponse(call: Call, response: Response) {
                val ok = response.use { it.isSuccessful }
                if (code != currentPairingCode) return
                if (ok) {
                    runOnUiThread {
                        statusText?.text = "Aguardando ativação..."
                        progressBar?.visibility = View.GONE
                    }
                    startPolling(code, System.currentTimeMillis())
                } else {
                    handler.postDelayed({ generateAndRegisterCode() }, 5000)
                }
            }
        })
    }

    private fun startPolling(code: String, registeredAt: Long) {
        handler.postDelayed(object : Runnable {
            override fun run() {
                val self = this
                if (code != currentPairingCode) return

                if (System.currentTimeMillis() - registeredAt > PAIRING_CODE_LIFETIME_MS) {
                    generateAndRegisterCode()
                    return
                }

                val request = Request.Builder()
                    .url("$SUPABASE_URL/rest/v1/pairing_codes?code=eq.$code&select=screen_id")
                    .get()
                    .addHeader("apikey", SUPABASE_KEY)
                    .addHeader("Authorization", "Bearer $SUPABASE_KEY")
                    .build()

                client.newCall(request).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        handler.postDelayed(self, 5000)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val body = response.use { if (it.isSuccessful) it.body?.string() else null }
                        if (code != currentPairingCode) return
                        if (body != null) {
                            try {
                                val jsonArray = JSONArray(body)
                                if (jsonArray.length() > 0) {
                                    val obj = jsonArray.getJSONObject(0)
                                    if (!obj.isNull("screen_id")) {
                                        saveAndStart(obj.getString("screen_id"))
                                        return
                                    }
                                }
                            } catch (e: Exception) {}
                        }
                        handler.postDelayed(self, 3000)
                    }
                })
            }
        }, 3000)
    }

    private fun saveAndStart(screenId: String) {
        currentPairingCode = null
        val sharedPref = getPreferences(Context.MODE_PRIVATE)
        with(sharedPref.edit()) {
            putString("screenId", screenId)
            apply()
        }
        runOnUiThread { startPlayer(screenId.trim()) }
    }

    private fun startPlayer(screenId: String) {
        currentScreenId = screenId
        destroyWebView()
        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webview)

        // Sem limpar o cache: o player guarda a página e os vídeos para funcionar sem internet
        setupWebView()
        webView?.loadUrl("$BASE_PLAYER_URL$screenId")
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun setupWebView() {
        webView?.let { view ->
            val settings = view.settings
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

            // Adiciona SignagePlayer ao final do UserAgent para o site reconhecer o App
            val defaultUA = settings.userAgentString
            settings.userAgentString = "$defaultUA SignagePlayer/2.0"

            view.addJavascriptInterface(WebAppInterface(), "Android")

            view.webChromeClient = WebChromeClient()
            view.webViewClient = object : WebViewClient() {
                @Deprecated("Deprecated in Java")
                override fun onReceivedError(v: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                    Log.e(TAG, "Erro WebView: $description")
                    v?.postDelayed({ v.reload() }, 10000)
                }

                // O navegador interno travou ou foi encerrado pelo sistema: recria o player em vez de fechar o app
                override fun onRenderProcessGone(v: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    Log.e(TAG, "WebView encerrada, recriando o player")
                    val screenId = currentScreenId
                    handler.post {
                        if (screenId != null) startPlayer(screenId) else showPairingScreen()
                    }
                    return true
                }
            }
        }
    }

    // Chamado pela página do player
    inner class WebAppInterface {
        // Rede em que a TV está: tipo, nome do Wi-Fi, faixa (MHz), sinal (dBm) e IP. O painel mostra no card da tela
        @Suppress("DEPRECATION")
        @JavascriptInterface
        fun getNetworkInfo(): String {
            val result = JSONObject()
            try {
                val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val active = cm.activeNetworkInfo
                if (active == null || !active.isConnected) {
                    result.put("type", "none")
                } else if (active.type == ConnectivityManager.TYPE_WIFI) {
                    result.put("type", "wifi")
                    val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                    val wi = wm.connectionInfo
                    if (wi != null) {
                        // Android 8.1+ esconde o nome sem permissão de localização: nesse caso vem "<unknown ssid>"
                        val ssid = wi.ssid?.trim('"')
                        if (!ssid.isNullOrEmpty() && ssid != "<unknown ssid>") result.put("ssid", ssid)
                        result.put("rssi", wi.rssi)
                        result.put("link_mbps", wi.linkSpeed)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) result.put("freq_mhz", wi.frequency)
                    }
                } else if (active.type == ConnectivityManager.TYPE_ETHERNET) {
                    result.put("type", "ethernet")
                } else {
                    result.put("type", active.typeName?.lowercase() ?: "other")
                }
                localIpv4()?.let { result.put("ip", it) }
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao ler a rede", e)
                result.put("type", "unknown")
            }
            return result.toString()
        }

        private fun localIpv4(): String? {
            return try {
                NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.toList() }
                    .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                    ?.hostAddress
            } catch (e: Exception) { null }
        }

        // Como o processo anterior do app terminou (Android 11+) e o último travamento; cada um é informado uma vez só
        @JavascriptInterface
        fun getLastExitInfo(): String {
            val result = JSONObject()
            try {
                val prefs = getSharedPreferences("diag", Context.MODE_PRIVATE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                    val info = am.getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull()
                    if (info != null && info.timestamp > prefs.getLong("reportedExitAt", 0L)) {
                        result.put("reason", exitReasonName(info.reason))
                        result.put("description", info.description ?: "")
                        result.put("at", info.timestamp)
                        prefs.edit().putLong("reportedExitAt", info.timestamp).apply()
                    }
                }
                val crash = prefs.getString("lastCrash", null)
                if (crash != null) {
                    result.put("crash", crash)
                    result.put("crash_at", prefs.getLong("lastCrashAt", 0L))
                    prefs.edit().remove("lastCrash").apply()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao ler motivo da saída anterior", e)
            }
            return result.toString()
        }

        // A tela foi excluída no painel: apaga o pareamento e mostra um novo código
        @JavascriptInterface
        fun resetPairing() {
            runOnUiThread {
                Log.w(TAG, "Tela não existe mais no painel, voltando ao pareamento")
                getPreferences(Context.MODE_PRIVATE).edit().remove("screenId").apply()
                currentScreenId = null
                destroyWebView()
                showPairingScreen()
            }
        }
    }

    private fun destroyWebView() {
        webView?.let { v ->
            (v.parent as? ViewGroup)?.removeView(v)
            v.stopLoading()
            v.destroy()
        }
        webView = null
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUI()
    }

    private fun hideSystemUI() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {}

    override fun onResume() {
        super.onResume()
        inForeground = true
        webView?.onResume()
        hideSystemUI()
    }

    override fun onPause() {
        super.onPause()
        inForeground = false
        webView?.onPause()
    }

    override fun onDestroy() {
        currentPairingCode = null
        handler.removeCallbacksAndMessages(null)
        destroyWebView()
        super.onDestroy()
    }
}
