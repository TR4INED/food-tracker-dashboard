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
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.MealType
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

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
    private val wanted = setOf(
        HealthPermission.getReadPermission(StepsRecord::class),
        HealthPermission.getReadPermission(ExerciseSessionRecord::class),
        HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class),
        HealthPermission.getReadPermission(NutritionRecord::class)
    )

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
        if (granted.containsAll(wanted)) {
            prefs.edit().putBoolean("askFailed", false).apply()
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
        if (prefs.getInt("permsVersion", 1) != PERMS_VERSION) {
            /* The app now asks for workouts as well as steps: one screen, once. */
            prefs.edit()
                .putInt("permsVersion", PERMS_VERSION)
                .putBoolean("askedOnce", false)
                .putBoolean("askFailed", false)
                .apply()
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
                showOk()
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
        if (!granted.containsAll(wanted)) {
            setState("permission", "", 0L)
            return false
        }
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val start = today.atStartOfDay(zone).toInstant()
        val end = Instant.now()
        return try {
            /* Totals for the day, not a page of records: Health Connect adds up
               every record that overlaps today, in this phone's own time zone. */
            val total = c.aggregate(
                AggregateRequest(
                    metrics = setOf(StepsRecord.COUNT_TOTAL),
                    timeRangeFilter = TimeRangeFilter.between(start, end)
                )
            )[StepsRecord.COUNT_TOTAL] ?: 0L

            val sessions = c.readRecords(
                ReadRecordsRequest(
                    recordType = ExerciseSessionRecord::class,
                    timeRangeFilter = TimeRangeFilter.between(start, end)
                )
            ).records

            val array = JSONArray()
            var workoutSteps = 0L
            for (session in sessions) {
                val minutes = Duration.between(session.startTime, session.endTime).toMinutes()
                if (minutes < 1) continue
                val window = TimeRangeFilter.between(session.startTime, session.endTime)
                val kcal = try {
                    val energy = c.aggregate(
                        AggregateRequest(
                            metrics = setOf(TotalCaloriesBurnedRecord.ENERGY_TOTAL),
                            timeRangeFilter = window
                        )
                    )[TotalCaloriesBurnedRecord.ENERGY_TOTAL]
                    if (energy == null) 0 else energy.inKilocalories.roundToInt()
                } catch (e: Throwable) {
                    0
                }
                if (kcal <= 0) continue
                val stepsInside = try {
                    c.aggregate(
                        AggregateRequest(
                            metrics = setOf(StepsRecord.COUNT_TOTAL),
                            timeRangeFilter = window
                        )
                    )[StepsRecord.COUNT_TOTAL] ?: 0L
                } catch (e: Throwable) {
                    0L
                }
                workoutSteps += stepsInside
                val item = JSONObject()
                item.put("id", session.metadata.id)
                item.put("type", exerciseName(session.exerciseType))
                item.put("title", session.title ?: "")
                item.put("start", session.startTime.toString())
                item.put("end", session.endTime.toString())
                item.put("minutes", minutes)
                item.put("kcal", kcal)
                item.put("steps", stepsInside)
                array.put(item)
            }

            /* Food that another app (MyFitnessPal, through Health Connect) has
               already logged for today. */
            val meals = JSONArray()
            try {
                val records = c.readRecords(
                    ReadRecordsRequest(
                        recordType = NutritionRecord::class,
                        timeRangeFilter = TimeRangeFilter.between(start, end)
                    )
                ).records
                for (record in records) {
                    val kcal = record.energy?.inKilocalories ?: 0.0
                    if (kcal <= 0.0) continue
                    val item = JSONObject()
                    item.put("id", record.metadata.id)
                    item.put("meal", mealName(record.mealType))
                    item.put("kcal", kcal.roundToInt())
                    item.put("protein", record.protein?.inGrams ?: 0.0)
                    item.put("fat", record.totalFat?.inGrams ?: 0.0)
                    item.put("carbs", record.totalCarbohydrate?.inGrams ?: 0.0)
                    item.put("at", record.startTime.toString())
                    meals.put(item)
                }
            } catch (e: Throwable) {
                /* no food from another app, or it was not readable: fine */
            }

            /* What the read actually saw, printed on the bar: the aggregate,
               the raw rows behind it, and every app that wrote them. */
            var rows = 0
            var rawSum = 0L
            val byOrigin = LinkedHashMap<String, Long>()
            try {
                val records = c.readRecords(
                    ReadRecordsRequest(
                        recordType = StepsRecord::class,
                        timeRangeFilter = TimeRangeFilter.between(start, end)
                    )
                ).records
                rows = records.size
                for (record in records) {
                    rawSum += record.count
                    val pkg = record.metadata.dataOrigin.packageName
                    byOrigin[pkg] = (byOrigin[pkg] ?: 0L) + record.count
                }
            } catch (e: Throwable) {
                /* leave the zeros */
            }
            var topPkg = ""
            var topSteps = 0L
            for (entry in byOrigin) {
                if (entry.value > topSteps) {
                    topPkg = entry.key
                    topSteps = entry.value
                }
            }
            val filtered = if (topPkg.isEmpty()) {
                -1L
            } else {
                try {
                    c.aggregate(
                        AggregateRequest(
                            metrics = setOf(StepsRecord.COUNT_TOTAL),
                            timeRangeFilter = TimeRangeFilter.between(start, end),
                            dataOriginFilter = setOf(DataOrigin(topPkg))
                        )
                    )[StepsRecord.COUNT_TOTAL] ?: -1L
                } catch (e: Throwable) {
                    -1L
                }
            }
            val origins = if (byOrigin.isEmpty()) {
                "no step rows"
            } else {
                byOrigin.entries.joinToString(", ") { it.key + " " + it.value }
            }
            val diag = "all " + total + " \u00b7 raw " + rawSum + " \u00b7 " + rows + " rows\n" +
                "workout steps " + workoutSteps + " (energy counted from the workouts, not from these steps)\n" +
                origins + "\n" +
                "top " + (if (topPkg.isEmpty()) "-" else topPkg) + " " + filtered + " filtered\n" +
                start.toString() + " \u2192 " + end.toString()

            storeState("ok", today.format(DateTimeFormatter.ISO_LOCAL_DATE), total, workoutSteps, array, meals, diag)
            true
        } catch (e: Throwable) {
            setState("error", "", 0L)
            false
        }
    }

    private fun setState(status: String, date: String, steps: Long) {
        storeState(status, date, steps, 0L, JSONArray(), JSONArray(), "")
    }

    private fun storeState(
        status: String,
        date: String,
        steps: Long,
        workoutSteps: Long,
        sessions: JSONArray,
        meals: JSONArray,
        diag: String
    ) {
        val json = JSONObject()
        json.put("status", status)
        json.put("date", date)
        json.put("steps", steps)
        json.put("workoutSteps", workoutSteps)
        json.put("sessions", sessions)
        json.put("meals", meals)
        json.put("syncedAt", Instant.now().toString())
        json.put("source", "Health Connect")
        prefs.edit()
            .putString("payload", json.toString())
            .putString("status", status)
            .putString("date", date)
            .putLong("steps", steps)
            .putInt("workouts", sessions.length())
            .putInt("meals", meals.length())
            .putString("diag", diag)
            .putString("syncedAt", Instant.now().toString())
            .apply()
    }

    private fun stateJson(): String =
        prefs.getString("payload", "") ?: "{\"status\":\"unknown\"}"

    private fun mealName(type: Int): String = when (type) {
        MealType.MEAL_TYPE_BREAKFAST -> "Breakfast"
        MealType.MEAL_TYPE_LUNCH -> "Lunch"
        MealType.MEAL_TYPE_DINNER -> "Dinner"
        MealType.MEAL_TYPE_SNACK -> "Snack"
        else -> "Food"
    }

    private fun exerciseName(type: Int): String = when (type) {
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING -> "Running"
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "Treadmill run"
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "Walking"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING -> "Cycling"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "Stationary bike"
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING -> "Strength training"
        ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING -> "Weightlifting"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL -> "Pool swim"
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA -> "Yoga"
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL -> "Elliptical"
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE -> "Rowing machine"
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "Hiking"
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE -> "Stair machine"
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING -> "HIIT"
        ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT -> "Workout"
        else -> "Exercise"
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
        parts.add(ZoneId.systemDefault().id)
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
            stripButton.setBackgroundColor(mint)
            stripButton.setTextColor(ink)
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

    /** Everything is fine: the number the app is holding, and a way to re-read it. */
    private fun showOk() {
        if (!::strip.isInitialized) return
        val steps = prefs.getLong("steps", 0L)
        val stamp = prefs.getString("syncedAt", "") ?: ""
        val time = try {
            DateTimeFormatter.ofPattern("HH:mm")
                .withZone(ZoneId.systemDefault())
                .format(Instant.parse(stamp))
        } catch (e: Throwable) {
            ""
        }
        val workouts = prefs.getInt("workouts", 0)
        val zone = ZoneId.systemDefault()
        val line = String.format(Locale.US, "%,d", steps) + " steps" +
            (if (workouts == 1) " \u00b7 1 workout" else if (workouts > 1) " \u00b7 " + workouts + " workouts" else "")
        /* The window and the moment of the read, so it can be held against
           what Health Connect's own screen says at the same time. */
        val since = DateTimeFormatter.ofPattern("HH:mm")
            .withZone(zone)
            .format(LocalDate.now(zone).atStartOfDay(zone).toInstant())
        val meals = prefs.getInt("meals", 0)
        val diag = prefs.getString("diag", "") ?: ""
        val detailLine = "since " + since + " " + zone.id +
            (if (time.isEmpty()) "" else " \u00b7 read " + time) +
            (if (meals == 1) " \u00b7 1 food record" else if (meals > 1) " \u00b7 " + meals + " food records" else "") +
            (if (diag.isEmpty()) "" else "\n" + diag)
        showStrip(line, "Refresh", detailLine, null, { refresh() }, {})
        stripButton.setBackgroundColor(Color.TRANSPARENT)
        stripButton.setTextColor(mint)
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
        const val FIVE_MINUTES = 2L * 60L * 1000L
        const val PERMS_VERSION = 3
        const val HC_PACKAGE = "com.google.android.apps.healthdata"
        const val HC_SETTINGS = "androidx.health.ACTION_HEALTH_CONNECT_SETTINGS"
    }
}
