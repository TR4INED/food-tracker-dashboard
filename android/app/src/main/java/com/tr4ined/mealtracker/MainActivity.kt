package com.tr4ined.mealtracker

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The dashboard in a WebView, with the phone's own step count read from
 * Health Connect (which is where Samsung Health puts it) and handed to the
 * page. No account, no server: the steps live on the phone.
 */
class MainActivity : ComponentActivity() {

    private val site = "https://tr4ined.github.io/food-tracker-dashboard/"

    private val ink = Color.parseColor("#0E1311")
    private val paper = Color.parseColor("#EDEAE3")
    private val mint = Color.parseColor("#7BD8B0")
    private val stripBg = Color.parseColor("#16201C")

    private lateinit var webView: WebView
    private lateinit var strip: LinearLayout
    private lateinit var stripText: TextView
    private lateinit var stripButton: Button

    private val prefs by lazy { getSharedPreferences("steps", Context.MODE_PRIVATE) }
    private val readSteps = HealthPermission.getReadPermission(StepsRecord::class)
    private val wanted = setOf(readSteps)

    private var loaded = false
    private var syncing = false
    private var askedThisLaunch = false
    private var stripAction: () -> Unit = {}

    private val client: HealthConnectClient? by lazy {
        try {
            HealthConnectClient.getOrCreate(this)
        } catch (e: Throwable) {
            null
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val poll = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, FIVE_MINUTES)
        }
    }

    private val askForSteps = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        if (granted.contains(readSteps)) {
            hideStrip()
            refresh()
        } else {
            showStrip("Steps are off, so nothing here can count them.", "Allow steps") { ask() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        onBackPressedDispatcher.addCallback(this) {
            if (webView.canGoBack()) webView.goBack() else finish()
        }
        if (sdkStatus() == HealthConnectClient.SDK_AVAILABLE) {
            refresh(firstLoad = true)
        } else {
            loaded = true
            loadSite()
            showStrip(unavailableText(), "Open Health Connect") { openHealthConnect() }
        }
    }

    override fun onResume() {
        super.onResume()
        if (loaded) refresh()
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, FIVE_MINUTES)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(poll)
    }

    // ---------------------------------------------------------------- steps

    private fun refresh(firstLoad: Boolean = false) {
        if (syncing) return
        syncing = true
        lifecycleScope.launch {
            val ok = syncNow()
            syncing = false
            if (firstLoad && !loaded) {
                loaded = true
                loadSite()
            } else if (loaded) {
                pushToPage()
            }
            if (ok) {
                hideStrip()
            } else {
                showStripForState()
            }
        }
    }

    private suspend fun syncNow(): Boolean {
        val c = client ?: run {
            setState("unavailable", "", 0L)
            return false
        }
        val granted = try {
            c.permissionController.getGrantedPermissions()
        } catch (e: Throwable) {
            emptySet<String>()
        }
        if (!granted.contains(readSteps)) {
            setState("permission", "", 0L)
            if (!askedThisLaunch) {
                askedThisLaunch = true
                ask()
            }
            return false
        }
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val start = today.atStartOfDay(zone).toInstant()
        val end = Instant.now()
        return try {
            /* The total for the day, not a page of records: Health Connect adds
               up every step record that overlaps today. */
            val response = c.aggregate(
                AggregateRequest(
                    metrics = setOf(StepsRecord.COUNT_TOTAL),
                    timeRangeFilter = TimeRangeFilter.between(start, end)
                )
            )
            val total = response[StepsRecord.COUNT_TOTAL] ?: 0L
            setState("ok", today.format(DateTimeFormatter.ISO_LOCAL_DATE), total)
            true
        } catch (e: Throwable) {
            setState("error", "", 0L)
            false
        }
    }

    private fun setState(status: String, date: String, steps: Long) {
        prefs.edit()
            .putString("status", status)
            .putString("date", date)
            .putLong("steps", steps)
            .putString("syncedAt", Instant.now().toString())
            .apply()
    }

    private fun stateJson(): String {
        val json = JSONObject()
        json.put("status", prefs.getString("status", "unknown") ?: "unknown")
        json.put("date", prefs.getString("date", "") ?: "")
        json.put("steps", prefs.getLong("steps", 0L))
        json.put("syncedAt", prefs.getString("syncedAt", "") ?: "")
        json.put("source", "Health Connect")
        return json.toString()
    }

    private fun pushToPage() {
        if (!::webView.isInitialized) return
        val script = "window.PhoneSteps && window.PhoneSteps.provide(" + stateJson() + ");"
        webView.post { webView.evaluateJavascript(script, null) }
    }

    private fun sdkStatus(): Int = try {
        HealthConnectClient.getSdkStatus(this)
    } catch (e: Throwable) {
        HealthConnectClient.SDK_UNAVAILABLE
    }

    private fun ask() {
        try {
            askForSteps.launch(wanted)
        } catch (e: Throwable) {
            showStrip("Could not open the Health Connect permission screen.", "Try again") { ask() }
        }
    }

    private fun openHealthConnect() {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.apps.healthdata"))
        try {
            startActivity(market)
        } catch (e: ActivityNotFoundException) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.apps.healthdata")))
        }
    }

    private fun unavailableText(): String =
        "Health Connect is not on this phone yet. It reads the steps Samsung Health already counts."

    private fun showStripForState() {
        when (prefs.getString("status", "")) {
            "permission" -> showStrip("meal tracker++ can count your steps from Samsung Health. Nothing leaves the phone.", "Allow steps") { ask() }
            "unavailable" -> showStrip(unavailableText(), "Open Health Connect") { openHealthConnect() }
            "error" -> showStrip("Health Connect would not hand over today's steps.", "Try again") { refresh() }
            else -> hideStrip()
        }
    }

    // ------------------------------------------------------------------- ui

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(ink)

        webView = WebView(this)
        webView.setBackgroundColor(ink)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.databaseEnabled = true
        webView.settings.cacheMode = WebSettings.LOAD_DEFAULT
        webView.settings.mediaPlaybackRequiresUserGesture = true
        webView.settings.setSupportZoom(false)
        webView.addJavascriptInterface(Bridge(), "AndroidSteps")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pushToPage()
            }
        }
        root.addView(webView, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        strip = LinearLayout(this)
        strip.orientation = LinearLayout.HORIZONTAL
        strip.gravity = Gravity.CENTER_VERTICAL
        strip.setBackgroundColor(stripBg)
        strip.setPadding(dp(16), dp(10), dp(10), dp(10))
        strip.visibility = View.GONE

        stripText = TextView(this)
        stripText.setTextColor(paper)
        stripText.textSize = 13f
        stripText.setLineSpacing(0f, 1.15f)

        stripButton = Button(this)
        stripButton.setTextColor(ink)
        stripButton.setBackgroundColor(mint)
        stripButton.textSize = 13f
        stripButton.isAllCaps = false
        stripButton.setOnClickListener { stripAction() }

        strip.addView(stripText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val buttonParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        buttonParams.leftMargin = dp(12)
        strip.addView(stripButton, buttonParams)
        root.addView(strip, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        setContentView(root)
    }

    private fun showStrip(message: String, action: String, onClick: () -> Unit) {
        if (!::strip.isInitialized) return
        stripText.text = message
        stripButton.text = action
        stripAction = onClick
        strip.visibility = View.VISIBLE
    }

    private fun hideStrip() {
        if (!::strip.isInitialized) return
        strip.visibility = View.GONE
    }

    private fun loadSite() {
        webView.loadUrl(site)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    inner class Bridge {
        @JavascriptInterface
        fun getSteps(): String = stateJson()

        @JavascriptInterface
        fun isAndroidApp(): Boolean = true
    }

    private companion object {
        const val FIVE_MINUTES = 5L * 60L * 1000L
    }
}
