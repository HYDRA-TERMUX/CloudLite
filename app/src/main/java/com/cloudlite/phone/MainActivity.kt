package com.cloudlite.phone

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var custom: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var retries = 0
    private val ui = Handler(Looper.getMainLooper())

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        web = WebView(this)
        setContentView(web)
        setupWeb()
        if (!Store.hasPassword(this)) showSettings(true) else begin()
    }

    private fun begin() {
        val need = arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        startForegroundService(Intent(this, CloudService::class.java))
        ui.postDelayed({ load() }, 700)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1) else askBatteryOnce()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        ui.postDelayed({ load() }, 300)
        askBatteryOnce()
    }

    private fun load() {
        web.loadUrl("http://127.0.0.1:${Store.PORT}/?t=${Store.token(this)}")
    }

    private fun askBatteryOnce() {
        if (Store.flag(this, "battery_asked")) return
        Store.setFlag(this, "battery_asked")
        askBattery()
    }

    private fun askBattery() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            } else {
                Toast.makeText(this, "Battery optimisation is already off for this app", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
        }
    }

    private fun setupWeb() {
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.settings.allowFileAccess = false
        web.addJavascriptInterface(Bridge(), "Android")
        web.setDownloadListener { url, _, cd, mime, _ -> download(url, cd, mime) }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                val u = req?.url ?: return false
                if (u.host == "127.0.0.1" || (u.path ?: "").startsWith("/api/")) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (e: Exception) { }
                return true
            }

            override fun onReceivedError(v: WebView?, req: WebResourceRequest?, err: WebResourceError?) {
                if (req != null && req.isForMainFrame && retries < 10) {
                    retries++
                    ui.postDelayed({ load() }, 800)
                }
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(v: View?, cb: WebChromeClient.CustomViewCallback?) {
                if (v == null) return
                if (custom != null) {
                    cb?.onCustomViewHidden(); return
                }
                custom = v
                customCb = cb
                setContentView(v)
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            }

            override fun onHideCustomView() {
                leaveFull()
            }

            override fun onShowFileChooser(
                w: WebView?,
                cb: ValueCallback<Array<Uri>>?,
                p: WebChromeClient.FileChooserParams?
            ): Boolean {
                if (cb == null || p == null) return false
                fileCb?.onReceiveValue(null)
                fileCb = cb
                return try {
                    startActivityForResult(p.createIntent(), 7)
                    true
                } catch (e: Exception) {
                    fileCb = null
                    false
                }
            }
        }
    }

    private fun leaveFull() {
        if (custom == null) return
        setContentView(web)
        custom = null
        customCb?.onCustomViewHidden()
        customCb = null
        window.decorView.systemUiVisibility = 0
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(rq: Int, rs: Int, d: Intent?) {
        if (rq == 7) {
            fileCb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(rs, d))
            fileCb = null
        } else {
            super.onActivityResult(rq, rs, d)
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (custom != null) leaveFull()
        else if (web.canGoBack()) web.goBack()
        else moveTaskToBack(true)
    }

    private fun download(url: String, cd: String?, mime: String?) {
        try {
            val name = URLUtil.guessFileName(url, cd, mime)
            val rq = DownloadManager.Request(Uri.parse(url))
                .setTitle(name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(rq)
            Toast.makeText(this, "Downloading $name", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Download failed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showSettings(first: Boolean) {
        val lay = LinearLayout(this)
        lay.orientation = LinearLayout.VERTICAL
        lay.setPadding(48, 24, 48, 0)
        val n = EditText(this)
        n.hint = "Phone name"
        n.setText(Store.name(this))
        val p = EditText(this)
        p.hint = if (first) "Password (use the same on all your phones)" else "New password (leave blank to keep)"
        p.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        lay.addView(n)
        lay.addView(p)
        val b = AlertDialog.Builder(this)
            .setTitle(if (first) "Set up Cloud Lite" else "Settings")
            .setView(lay)
            .setPositiveButton("Save", null)
        if (first) b.setCancelable(false) else b.setNegativeButton("Cancel", null)
        val d = b.create()
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pw = p.text.toString()
            if ((first || pw.isNotEmpty()) && pw.length < 4) {
                p.error = "At least 4 characters"
                return@setOnClickListener
            }
            val nm = n.text.toString().trim().ifEmpty { Build.MODEL ?: "Phone" }
            Store.save(this, nm, pw)
            d.dismiss()
            retries = 0
            if (first) begin() else load()
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun settings() {
            runOnUiThread { showSettings(false) }
        }

        @JavascriptInterface
        fun battery() {
            runOnUiThread { askBattery() }
        }
    }
}
