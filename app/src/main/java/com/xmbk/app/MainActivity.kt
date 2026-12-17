package com.xmbk.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : Activity() {
    companion object {
        @Volatile
        var instance: MainActivity? = null
    }

    /** Jembatan JS -> Android: halaman memberi tahu judul lagu & status putar untuk notifikasi. */
    private inner class Bridge {
        @JavascriptInterface
        fun nowPlaying(title: String?, playing: Boolean) {
            KeepAliveService.update(title ?: "", playing)
        }
    }

    /** Dipakai notifikasi untuk menjalankan perintah (next/prev/toggle) di halaman web. */
    fun runJs(js: String) {
        runOnUiThread { if (!destroyed) web.evaluateJavascript(js, null) }
    }

    private val home = "http://127.0.0.1:8010/"
    private lateinit var web: WebView

    @Volatile private var polling = false
    @Volatile private var destroyed = false
    private var triedStart = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        setContentView(web)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
        }
        web.addJavascriptInterface(Bridge(), "XMBAndroid")
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) waitServer()
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host
                if (host == "127.0.0.1" || host == "localhost") return false
                try { startActivity(Intent(Intent.ACTION_VIEW, request.url)) } catch (e: Exception) {}
                return true
            }
        }

        startForegroundService(Intent(this, KeepAliveService::class.java))
        askPermissions()
        waitServer()
    }

    /** Tunggu server Termux siap, lalu muat launcher. Kalau belum jalan, coba nyalakan lewat Termux. */
    private fun waitServer() {
        if (polling || destroyed) return
        polling = true
        thread {
            var shown = false
            while (!destroyed) {
                if (ping()) {
                    runOnUiThread { if (!destroyed) web.loadUrl(home) }
                    break
                }
                if (!shown) {
                    shown = true
                    runOnUiThread { if (!destroyed) showWaiting() }
                    if (!triedStart) {
                        triedStart = true
                        startTermuxServer()
                    }
                }
                try { Thread.sleep(2000) } catch (e: InterruptedException) { break }
            }
            polling = false
        }
    }

    private fun ping(): Boolean = try {
        val c = URL(home).openConnection() as HttpURLConnection
        c.connectTimeout = 800
        c.readTimeout = 1500
        val ok = c.responseCode in 200..399
        c.disconnect()
        ok
    } catch (e: Exception) {
        false
    }

    private fun showWaiting() {
        val html = "<html><body style='margin:0;background:#000;color:#fff;font-family:sans-serif;" +
            "display:flex;align-items:center;justify-content:center;height:100vh;text-align:center'>" +
            "<div>Menunggu server XMB...<br><br><small style='color:#888'>Kalau tidak jalan sendiri, " +
            "buka Termux lalu ketik:<br>python xmbk.py run</small></div></body></html>"
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    /** Butuh: allow-external-apps=true di ~/.termux/termux.properties + izin RUN_COMMAND. Gagal = diabaikan. */
    private fun startTermuxServer() {
        try {
            val i = Intent("com.termux.RUN_COMMAND")
            i.setClassName("com.termux", "com.termux.app.RunCommandService")
            i.putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
            i.putExtra(
                "com.termux.RUN_COMMAND_ARGUMENTS",
                arrayOf(
                    "-c",
                    "cd \"\$(dirname \"\$(find \$HOME -name xmbk.py -not -path '*/.*' | head -1)\")\" && python xmbk.py run"
                )
            )
            i.putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home")
            i.putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            startService(i)
        } catch (e: Exception) {
        }
    }

    private fun askPermissions() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else {
            askBattery()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        askBattery()
    }

    /** Minta "tanpa batasan baterai" sekali saja, supaya Android tidak mematikan app di latar belakang. */
    private fun askBattery() {
        val pm = getSystemService(PowerManager::class.java)
        val sp = getSharedPreferences("xmbk", MODE_PRIVATE)
        if (!pm.isIgnoringBatteryOptimizations(packageName) && !sp.getBoolean("asked", false)) {
            sp.edit().putBoolean("asked", true).apply()
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
            }
        }
    }

    override fun onResume() {
        super.onResume()
        web.resumeTimers()
    }

    // Sengaja TIDAK memanggil web.onPause() agar musik tetap jalan di latar belakang.

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else moveTaskToBack(true)
    }

    override fun onDestroy() {
        destroyed = true
        if (instance === this) instance = null
        stopService(Intent(this, KeepAliveService::class.java))
        web.destroy()
        super.onDestroy()
    }
}
