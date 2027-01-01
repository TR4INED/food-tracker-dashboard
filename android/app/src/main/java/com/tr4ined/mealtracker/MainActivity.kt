package com.tr4ined.mealtracker

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
import androidx.lifecycle.Lifecycle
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
 *
 * Health Connect itself is not the same on every phone: on Android 14 and
 * later it is part of the system, on Android 13 and below it is an app from
 * the Play Store. Every state it can be in is spelled out on the strip at the
 * bottom of the screen, with the one action that fixes it.
 */
class MainActivity : ComponentActivity() {

    private val site = "https://tr4ined.github.io/food-tracker-dashboard/"

    private val ink = Color.parseColor("#0E1311")
    private val paper = Color.parseColor("#EDEAE3")
    private val muted = Color.parseColor("#8A9A93")
    private val mint = Color.parseColor("#7BD8B0")
    private val stripBg = Color.parseColor("#16201C")

    private lateinit var webView: WebView
    private lateinit var strip: LinearLayout
    private lateinit var stripText: TextView
    private lateinit var stripDetail: TextView
    private lateinit var stripButton: Button
    private lateinit var stripSecond: Button

    private val prefs by lazy { getSharedPreferences("steps", Context.MODE_PRIVATE) }
    private val readSteps = HealthPermission.getReadPermission(StepsRecord::class)
    private val wanted = setOf(readSteps)

    private var loaded = false
    private var syncing = false

    /* Not cached: if Health Connect gets installed or updated while the app is
       open, the next look has to see it. */
    private fun hcClient(): HealthConnectClient? = try {
        HealthConnectClient.getOrCreate(this)
    } catch (e: Throwable) {
        null
    }

    private val handler = Handler(Looper.getMainLooper())

    private val poll = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, FIVE_MINUTES)
        }
    }

    /** The permission screen never came back: Health Connect is not opening. */
    private val askWatchdog = object : Runnable {
        override fun run() {
            prefs.edit().putBoolean("askFailed", true).apply()
            showStripForState()
        }
    }

    /** Asked once, a moment after the first screen is up, never from onCreate. */
    private val firstAsk = object : Runnable {
        override fun run() {
            /* Health Connect only opens its permission screen for an app that
               is in front of the user, so wait for that rather than firing. */
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                handler.postDelayed(this, 800)
                return
            }
            prefs.edit().putBoolean("askedOnce", true).apply()
            ask()
        }
    }

    private val askForSteps = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        handler.removeCallbacks(askWatchdog)
        if (granted.contains(readSteps)) {
            prefs.edit().putBoolean("askFailed", false).apply()
            hideStrip()
            refresh()
        } else {
            prefs.edit().putBoolean("askFailed", false).apply()
            showStrip(
                "Steps are still off, so nothing here can count them.",
                "Allow steps",
                detail(),
                "Open Health Connect",
                { ask() },
                { openHealthConnect() }
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        onBackPressedDispatcher.addCallback(this) {
            if (webView.canGoBack()) webView.goBack() else finish()
        }
        if (wantsRationale(intent)) {
            showRationale()
        }
        if (probe().ready) {
            refresh(firstLoad = true)
        } else {
            loaded = true
            loadSite()
            showUnavailable()
        }
    }

    override fun onResume() {
        super.onResume()
        if (loaded) refresh()
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, FIVE_MINUTES)
        if (!prefs.getBoolean("askedOnce", false)) {
            handler.removeCallbacks(firstAsk)
            handler.postDelayed(firstAsk, 900)
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(poll)
        handler.removeCallbacks(firstAsk)
    }

    /** Health Connect's privacy link, on 13 and below and on 14 and later. */
    private fun wantsRationale(intent: Intent?): Boolean {
        val action = intent?.action ?: return false
        return action == "android.intent.action.VIEW_PERMISSION_USAGE" ||
            action == "androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE"
    }

    private fun showRationale() {
        try {
            AlertDialog.Builder(this)
                .setTitle("Steps, and nothing else")
                .setMessage(
                    "meal tracker++ reads one thing from Health Connect: how many steps you have taken today. " +
                        "It reads them so the Burn and Daily tabs can count them without you typing them in. " +
                        "The number stays on this phone. Nothing is uploaded, and no other health data is read or written."
                )
                .setPositiveButton("Close", null)
                .show()
        } catch (e: Throwable) {
            /* never let the dialog stop the app */
        }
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
        val c = hcClient() ?: run {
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

    // ------------------------------------------------------ health connect

    private fun hcStatus(): Int = try {
        HealthConnectClient.getSdkStatus(this)
    } catch (e: Throwable) {
        HealthConnectClient.SDK_UNAVAILABLE
    }

    /** Is there anything on this phone that can show Health Connect's screens? */
    private fun hcUiPresent(): Boolean = try {
        packageManager.resolveActivity(Intent(HC_SETTINGS), 0) != null
    } catch (e: Throwable) {
        false
    }

    /**
     * What Health Connect actually looks like on this phone. The SDK's own
     * answer is not enough on its own: a phone can answer "available" with an
     * app that is not installed, is turned off, or has no screens to show.
     */
    private fun probe(): Probe {
        var installed = false
        var enabled = false
        var version = ""
        try {
            val info = packageManager.getPackageInfo(HC_PACKAGE, 0)
            installed = true
            version = info.versionName ?: ""
            enabled = info.applicationInfo?.enabled == true
        } catch (e: Throwable) {
            installed = false
        }
        return Probe(
            android = Build.VERSION.RELEASE ?: "?",
            installed = installed,
            enabled = enabled,
            version = version,
            sdk = hcStatus(),
            screens = hcUiPresent()
        )
    }

    private fun detail(): String {
        val p = probe()
        val parts = ArrayList<String>()
        parts.add("Android " + p.android)
        if (!p.installed) {
            parts.add("Health Connect not installed")
        } else if (!p.enabled) {
            parts.add("Health Connect turned off")
        } else {
            parts.add("Health Connect " + (if (p.version.isEmpty()) "installed" else p.version))
        }
        parts.add("sdk " + p.sdk)
        if (!p.screens) parts.add("no screens")
        return parts.joinToString(" \u00b7 ")
    }

    private fun ask() {
        /* Always try the real request first: a phone can have a working
           Health Connect whose settings screen does not answer the intent. */
        try {
            askForSteps.launch(wanted)
            handler.removeCallbacks(askWatchdog)
            handler.postDelayed(askWatchdog, 6000)
        } catch (e: Throwable) {
            prefs.edit().putBoolean("askFailed", true).apply()
            showStripForState()
        }
    }

    private fun openHealthConnect() {
        val tries = listOf(
            Intent(HC_SETTINGS),
            Intent("android.settings.HEALTH_CONNECT_SETTINGS"),
            Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + HC_PACKAGE)),
            Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + HC_PACKAGE))
        )
        for (intent in tries) {
            try {
                startActivity(intent)
                return
            } catch (e: Throwable) {
                /* next one */
            }
        }
        showStrip(
            "Nothing on this phone would open Health Connect. In Settings, search for Health Connect and allow meal tracker++ to read Steps.",
            null,
            detail(),
            null,
            {},
            {}
        )
    }

    private fun openPlayStore() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + HC_PACKAGE)))
            return
        } catch (e: Throwable) {
            /* fall through to the web listing */
        }
        try {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=" + HC_PACKAGE)
                )
            )
        } catch (e: Throwable) {
            showStrip(
                "Could not open the Play Store. Install Health Connect from the Play Store, then come back.",
                null,
                detail(),
                null,
                {},
                {}
            )
        }
    }

    private fun showUnavailable() {
        val p = probe()
        when {
            !p.installed -> showStrip(
                "Health Connect is not on this phone. It is the free app from Google that reads the steps Samsung Health already counts.",
                "Play Store",
                detail(),
                "Try anyway",
                { openPlayStore() },
                { ask() }
            )
            !p.enabled -> showStrip(
                "Health Connect is on this phone but turned off.",
                "Turn it on",
                detail(),
                "Play Store",
                { openAppInfo() },
                { openPlayStore() }
            )
            p.sdk == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> showStrip(
                "Health Connect is on this phone but too old to share steps. Update it, then come back.",
                "Update",
                detail(),
                "Play Store",
                { openPlayStore() },
                { openAppInfo() }
            )
            !p.screens -> showStrip(
                "Health Connect is on this phone but its screens are not opening. Updating it from the Play Store usually brings them back.",
                "Play Store",
                detail(),
                "Try anyway",
                { openPlayStore() },
                { ask() }
            )
            else -> showStrip(
                "Health Connect is not ready on this phone yet.",
                "Play Store",
                detail(),
                "Try anyway",
                { openPlayStore() },
                { ask() }
            )
        }
    }

    private fun openAppInfo() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + HC_PACKAGE)
                )
            )
        } catch (e: Throwable) {
            openPlayStore()
        }
    }

    private fun showStripForState() {
        val status = prefs.getString("status", "") ?: ""
        val asked = prefs.getBoolean("askedOnce", false)
        val failed = prefs.getBoolean("askFailed", false)
        when (status) {
            "permission" -> {
                if (!probe().ready) {
                    showUnavailable()
                } else if (!probe().screens) {
                    showStrip(
                        "Health Connect is on this phone but its screens are not opening. Install or update it, then come back.",
                        "Play Store",
                        detail(),
                        "Try again",
                        { openPlayStore() },
                        { refresh() }
                    )
                } else if (failed) {
                    showStrip(
                        "Health Connect did not show its permission screen. Open it and allow meal tracker++ to read Steps.",
                        "Open Health Connect",
                        detail(),
                        "Allow steps",
                        { openHealthConnect() },
                        { ask() }
                    )
                } else if (asked) {
                    showStrip(
                        "Steps are off, so nothing here can count them.",
                        "Allow steps",
                        detail(),
                        "Open Health Connect",
                        { ask() },
                        { openHealthConnect() }
                    )
                } else {
                    showStrip(
                        "meal tracker++ can count your steps from Samsung Health. Nothing leaves the phone.",
                        "Allow steps",
                        detail(),
                        "Open Health Connect",
                        { ask() },
                        { openHealthConnect() }
                    )
                }
            }
            "unavailable" -> showUnavailable()
            "error" -> showStrip(
                "Health Connect would not hand over today's steps.",
                "Try again",
                detail(),
                "Open Health Connect",
                { refresh() },
                { openHealthConnect() }
            )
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
        strip.orientation = LinearLayout.VERTICAL
        strip.setBackgroundColor(stripBg)
        strip.setPadding(dp(16), dp(10), dp(16), dp(12))
        strip.visibility = View.GONE

        stripText = TextView(this)
        stripText.setTextColor(paper)
        stripText.textSize = 13f
        stripText.setLineSpacing(0f, 1.15f)

        stripDetail = TextView(this)
        stripDetail.setTextColor(muted)
        stripDetail.textSize = 11f
        stripDetail.visibility = View.GONE

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        row.setPadding(0, dp(8), 0, 0)

        stripSecond = Button(this)
        stripSecond.setTextColor(mint)
        stripSecond.setBackgroundColor(Color.TRANSPARENT)
        stripSecond.textSize = 13f
        stripSecond.isAllCaps = false
        stripSecond.setOnClickListener { }

        stripButton = Button(this)
        stripButton.setTextColor(ink)
        stripButton.setBackgroundColor(mint)
        stripButton.textSize = 13f
        stripButton.isAllCaps = false
        stripButton.setOnClickListener { }

        row.addView(stripSecond, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        row.addView(stripButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        strip.addView(stripText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        strip.addView(stripDetail, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        strip.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(strip, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        setContentView(root)
    }

    private fun showStrip(
        message: String,
        action: String?,
        detailText: String?,
        second: String?,
        onAction: () -> Unit,
        onSecond: () -> Unit
    ) {
        if (!::strip.isInitialized) return
        stripText.text = message
        if (detailText.isNullOrEmpty()) {
            stripDetail.visibility = View.GONE
        } else {
            stripDetail.text = detailText
            stripDetail.visibility = View.VISIBLE
        }
        if (action.isNullOrEmpty()) {
            stripButton.visibility = View.GONE
        } else {
            stripButton.text = action
            stripButton.visibility = View.VISIBLE
            stripButton.setOnClickListener { onAction() }
        }
        if (second.isNullOrEmpty()) {
            stripSecond.visibility = View.GONE
        } else {
            stripSecond.text = second
            stripSecond.visibility = View.VISIBLE
            stripSecond.setOnClickListener { onSecond() }
        }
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

    private data class Probe(
        val android: String,
        val installed: Boolean,
        val enabled: Boolean,
        val version: String,
        val sdk: Int,
        val screens: Boolean
    ) {
        val ready: Boolean
            get() = installed && enabled && sdk == HealthConnectClient.SDK_AVAILABLE
    }

    private companion object {
        const val FIVE_MINUTES = 5L * 60L * 1000L
        const val HC_PACKAGE = "com.google.android.apps.healthdata"
        const val HC_SETTINGS = "androidx.health.ACTION_HEALTH_CONNECT_SETTINGS"
    }
}
