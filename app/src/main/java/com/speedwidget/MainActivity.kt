package com.speedwidget

import android.Manifest
import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt
import org.json.JSONArray

/**
 * Clean home screen (current speed, start/stop, add widget,
 * settings), grouped settings with an icon per group, a fullscreen
 * gauge, a mirrored HUD, in-app how-to, and the in-app updater with
 * real pause/resume. Location never leaves the phone; the internet
 * is used only for updates.
 */
class MainActivity : Activity() {

    private var screen = "home"
    private var howtoReturn = "home"

    // Home / fullscreen live views, refreshed by the poller.
    private var homeSpeedView: TextView? = null
    private var homeStatusView: TextView? = null
    private var homeToggleBtn: Button? = null
    private var fullscreenImage: ImageView? = null
    private var hudSpeedView: TextView? = null

    private val pollHandler = Handler(Looper.getMainLooper())
    private val poller = object : Runnable {
        override fun run() {
            refreshLiveViews()
            pollHandler.postDelayed(this, 500L)
        }
    }

    // In-app update state. The partial download lives in filesDir so
    // pause/resume survives closing the app.
    private var updateStatusView: TextView? = null
    private var updateProgressView: ProgressBar? = null
    private var checkUpdateBtn: Button? = null
    private var downloadUpdateBtn: Button? = null
    private var pauseUpdateBtn: Button? = null
    private var installUpdateBtn: Button? = null
    private var lastUpdateStatus = ""
    private var latestTag: String? = null
    private var latestNumber = 0L
    private var latestApkUrl: String? = null
    private var latestApkSize = -1L
    @Volatile private var downloading = false
    @Volatile private var pauseRequested = false
    @Volatile private var downloadConn: HttpURLConnection? = null
    private var checkingUpdate = false
    private var pendingInstall = false
    private var expectingExternal = false
    private var autoCheckDone = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Trip totals may be newer in prefs than in live state if the
        // service is not running.
        if (!SpeedState.running) {
            SpeedState.maxKmh = Prefs.tripMaxKmh(this)
            SpeedState.distanceM = Prefs.tripDistanceM(this)
            SpeedState.movingSeconds = Prefs.tripMovingSeconds(this)
        }
        if (intent?.getBooleanExtra(EXTRA_OPEN_SETTINGS, false) == true) {
            showSettings()
        } else {
            showHome()
        }
        if (Prefs.autoUpdateCheck(this) && !autoCheckDone) {
            autoCheckDone = true
            checkForUpdate(silent = true)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_SETTINGS, false)) showSettings()
    }

    override fun onResume() {
        super.onResume()
        pollHandler.post(poller)
        if (expectingExternal) {
            expectingExternal = false
            if (pendingInstall && canInstallPackages()) {
                pendingInstall = false
                openInstaller()
            } else if (pendingInstall) {
                setUpdateStatus(
                    "بعد ما انسمح لسرعتي بتثبيت التطبيقات. اضغط «تثبيت التحديث» واسمح له من الشاشة اللي تفتح."
                )
            }
            refreshUpdateButtons()
        }
    }

    override fun onPause() {
        pollHandler.removeCallbacks(poller)
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            screen.startsWith("group_") -> showSettings()
            screen == "settings" -> showHome()
            screen == "howto" -> if (howtoReturn == "settings") showSettings() else showHome()
            screen == "fullscreen" || screen == "hud" -> showHome()
            else -> super.onBackPressed()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_LOCATION && !hasFineLocation()) {
            Toast.makeText(
                this,
                "بدون الموقع الدقيق ما تنقاس السرعة. الموقع التقريبي ما يكفي لعداد سرعة.",
                Toast.LENGTH_LONG
            ).show()
        }
        // Rebuild the current screen so permission states are fresh.
        when {
            screen == "home" -> showHome()
            screen == "group_mode" -> showGroupMode()
        }
    }

    // ---------- live refresh ----------

    private fun statusText(): String = when {
        !SpeedState.running -> "القياس واكف. اضغط تشغيل أو اضغط الويدجت بالشاشة الرئيسية."
        SpeedState.gpsProviderOff -> "GPS مطفي من إعدادات الهاتف، شغّله حتى تنقاس السرعة."
        SpeedState.sleeping -> "يتحسس الحركة… GPS يشتغل وحده من تتحرك السيارة."
        SpeedState.gpsActive -> "دا يقيس السرعة من GPS، ويبقى شغال حتى لو سديت التطبيق."
        else -> ""
    }

    private fun refreshLiveViews() {
        if (screen == "home") {
            homeSpeedView?.text = if (SpeedState.running) {
                SpeedState.speedKmh.roundToInt().toString()
            } else {
                "--"
            }
            homeSpeedView?.setTextColor(
                if (SpeedState.overLimit && SpeedState.gpsActive) RED else DARK
            )
            homeStatusView?.text = statusText()
            homeToggleBtn?.text = if (SpeedState.running) "إيقاف القياس" else "تشغيل القياس"
        }
        if (screen == "fullscreen") {
            val image = fullscreenImage ?: return
            val w = if (image.width > 0) image.width else resources.displayMetrics.widthPixels
            val h = if (image.height > 0) image.height else resources.displayMetrics.heightPixels
            image.setImageBitmap(
                WidgetRenderer.render(
                    this, w, h, styleOverride = Prefs.STYLE_GAUGE, showGear = false
                )
            )
        }
        if (screen == "hud") {
            hudSpeedView?.text = if (SpeedState.running) {
                SpeedState.speedKmh.roundToInt().toString()
            } else {
                "--"
            }
            hudSpeedView?.setTextColor(
                if (SpeedState.overLimit && SpeedState.gpsActive) RED else Color.WHITE
            )
        }
    }

    // ---------- home ----------

    private fun showHome() {
        screen = "home"
        leaveImmersive()
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val root = column()
        root.addView(text("سرعتي", 30f, bold = true))
        root.addView(text("سرعة السيارة من GPS، بالويدجت أو هنا", 15f).apply {
            setTextColor(GRAY)
        })

        val speed = text("--", 96f, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, 0)
        }
        homeSpeedView = speed
        root.addView(speed)
        root.addView(text("كم / ساعة", 18f).apply {
            gravity = Gravity.CENTER
            setTextColor(GRAY)
        })
        val status = text(statusText(), 15f).apply {
            gravity = Gravity.CENTER
            setTextColor(GRAY)
            setPadding(dp(8), dp(12), dp(8), 0)
        }
        homeStatusView = status
        root.addView(status)

        if (!hasFineLocation() || !hasNotificationPermission()) {
            root.addView(button("⚠ أكو إذن ناقص، اضغط حتى تكمله") { showGroupMode() })
        }

        val toggle = button(if (SpeedState.running) "إيقاف القياس" else "تشغيل القياس") {
            toggleMeasuring()
        }
        homeToggleBtn = toggle
        root.addView(toggle)

        if (canPinWidget()) {
            root.addView(button("إضافة الويدجت للشاشة الرئيسية") { pinWidget() })
        }
        root.addView(button("عداد شاشة كاملة") { showFullscreen() })
        root.addView(button("⚙ الإعدادات") { showSettings() })
        root.addView(button("📖 شلون أستعمله؟") {
            howtoReturn = "home"
            showHowto()
        })
        setContentView(scroll(root))
        refreshLiveViews()
    }

    private fun toggleMeasuring() {
        if (SpeedState.running) {
            SpeedService.stop(this)
            // Give the service a moment to reset state, then redraw.
            pollHandler.postDelayed({ refreshLiveViews() }, 300L)
            return
        }
        if (!hasFineLocation()) {
            requestLocationPermission()
            return
        }
        if (!hasNotificationPermission()) requestNotificationPermission()
        SpeedService.start(this)
        pollHandler.postDelayed({ refreshLiveViews() }, 300L)
    }

    private fun canPinWidget(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return try {
            AppWidgetManager.getInstance(this).isRequestPinAppWidgetSupported
        } catch (e: Exception) {
            false
        }
    }

    private fun pinWidget() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val manager = AppWidgetManager.getInstance(this)
            val provider = ComponentName(this, SpeedWidgetProvider::class.java)
            if (!manager.requestPinAppWidget(provider, null, null)) {
                Toast.makeText(
                    this,
                    "ما كدرت أضيفه من هنا. اضغط مطولاً على الشاشة الرئيسية ← ويدجت ← سرعتي.",
                    Toast.LENGTH_LONG
                ).show()
            }
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "اضغط مطولاً على الشاشة الرئيسية ← ويدجت ← سرعتي.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // ---------- settings groups ----------

    private fun showSettings() {
        screen = "settings"
        leaveImmersive()
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val root = column()
        root.addView(text("⚙ الإعدادات", 26f, bold = true))
        root.addView(groupButton("🎨", "الشكل والويدجت", "شكل العداد ولون النص والتفاصيل والبوصلة ودقة GPS") {
            showGroupStyle()
        })
        root.addView(groupButton("▶", "وضع التشغيل", "ضغطة من الويدجت أو دائم ذكي، والأذونات") {
            showGroupMode()
        })
        root.addView(groupButton("🔔", "التنبيهات والرحلة", "تنبيه التجاوز وأعلى سرعة والمسافة والإيقاف التلقائي") {
            showGroupAlerts()
        })
        root.addView(groupButton("🖥", "الشاشة الكاملة وHUD", "عداد يملي الشاشة وانعكاس على الجام الأمامي") {
            showGroupScreen()
        })
        root.addView(groupButton("🔄", "التحديثات والمشاركة", "تحديث داخل التطبيق ومشاركة ملف التطبيق") {
            showGroupUpdates()
        })
        root.addView(groupButton("📖", "شلون أستعمله؟", "إضافة الويدجت وتصغيره وتكبيره والتشغيل بضغطة") {
            howtoReturn = "settings"
            showHowto()
        })
        setContentView(scroll(root))
    }

    private fun groupHeader(root: LinearLayout, title: String) {
        root.addView(text(title, 24f, bold = true))
    }

    private fun showGroupStyle() {
        screen = "group_style"
        val root = column()
        groupHeader(root, "🎨 الشكل والويدجت")
        root.addView(sectionLabel("شكل الويدجت"))
        root.addView(choiceRow(
            listOf("رقم كبير" to Prefs.STYLE_NUMBER, "عداد بقوس" to Prefs.STYLE_GAUGE, "شفاف" to Prefs.STYLE_TRANSPARENT),
            Prefs.style(this)
        ) { value ->
            Prefs.setStyle(this, value)
            SpeedWidgetProvider.updateAll(this)
            showGroupStyle()
        })
        root.addView(hint("يتغير شكل الويدجت فوراً. العداد بقوس يوصل 200 كم/ساعة ويتلون أخضر ثم كهرماني ثم أحمر."))
        val preview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(150)
            ).apply { topMargin = dp(12) }
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(WidgetRenderer.render(this@MainActivity, dp(340), dp(150)))
        }
        root.addView(preview)

        root.addView(sectionLabel("لون نص الشكل الشفاف"))
        root.addView(choiceRow(
            listOf("فاتح" to 1, "داكن" to 0),
            if (Prefs.transparentLightText(this)) 1 else 0
        ) { value ->
            Prefs.setTransparentLightText(this, value == 1)
            SpeedWidgetProvider.updateAll(this)
            showGroupStyle()
        })
        root.addView(hint("يخص الشكل الشفاف بس: اختار الفاتح إذا خلفيتك غامقة، والداكن إذا خلفيتك فاتحة."))

        root.addView(switchRow(
            "إظهار التفاصيل بالويدجت",
            "إذا طفيته يبقى بالويدجت الرقم والوحدة بس، وتختفي إحصاءات الرحلة (الأعلى والمسافة والمتوسط) والبوصلة ودقة GPS بكل الأحجام. سطر «اضغط للتشغيل» يبقى ظاهراً، وأزرار التفاصيل الثانية ما تتغير قيمها.",
            Prefs.widgetDetailsOn(this)
        ) { value ->
            Prefs.setWidgetDetailsOn(this, value)
            SpeedWidgetProvider.updateAll(this)
            showGroupStyle()
        })
        root.addView(switchRow(
            "اتجاه البوصلة",
            "يبين اتجاهك بالعربي (شمال شرقي، جنوب…) بخط صغير بالويدجت الكبير.",
            Prefs.compassOn(this)
        ) { value ->
            Prefs.setCompassOn(this, value)
            SpeedWidgetProvider.updateAll(this)
        })
        root.addView(switchRow(
            "دقة GPS",
            "يبين دقة الموقع بالمتر (±) بخط صغير، حتى تعرف شكد القراءة مضبوطة.",
            Prefs.gpsAccuracyOn(this)
        ) { value ->
            Prefs.setGpsAccuracyOn(this, value)
            SpeedWidgetProvider.updateAll(this)
        })
        root.addView(hint(
            "تصغير الويدجت وتكبيره: اضغط عليه مطولاً بالشاشة الرئيسية واسحب من الزوايا، ويصغر حتى حجم الأيقونة (خلية وحدة) فيبين الرقم وحده. " +
                "بالحجم الصغير يبين الرقم بس، وبالمتوسط والكبير تطلع التفاصيل المفعّلة."
        ))
        setContentView(scroll(root))
    }

    private fun showGroupMode() {
        screen = "group_mode"
        val root = column()
        groupHeader(root, "▶ وضع التشغيل")
        root.addView(choiceRow(
            listOf("ضغطة من الويدجت" to Prefs.MODE_TAP, "دائم ذكي" to Prefs.MODE_SMART),
            Prefs.runMode(this)
        ) { value ->
            Prefs.setRunMode(this, value)
            if (SpeedState.running) {
                // Re-apply at once: start() on a running service just
                // re-runs its mode logic.
                SpeedService.start(this)
            }
            showGroupMode()
        })
        root.addView(hint(
            "ضغطة من الويدجت: تضغط الويدجت يبدي يقيس، وتضغطه مرة ثانية يوكف. الأخف على البطارية.\n\n" +
                "دائم ذكي: يبقى يتحسس الحركة بحساس منخفض الصرف، ويشغّل GPS بس من تتحرك السيارة " +
                "ويطفيه بعد الوقوف، والويدجت يبين أنه يتحسس. إشعاره ثابت طول الوقت، ويصرف " +
                "بطارية أكثر شوية، وممكن يتأخر ثواني ببداية المشوار يلا يلقط. " +
                "إذا سويت إيقاف إجباري للتطبيق أو طفيت الهاتف، يحتاج ضغطة وحدة حتى يرجع."
        ))

        root.addView(sectionLabel("الأذونات"))
        root.addView(permissionRow(
            "الموقع الدقيق",
            "ضروري لقياس السرعة من GPS. موقعك يبقى بهاتفك وما يروح لأي مكان.",
            hasFineLocation()
        ) { requestLocationPermission() })
        root.addView(permissionRow(
            "الإشعارات",
            "حتى يبين الإشعار الصغير أثناء القياس، وهو شرط أندرويد حتى ما يوكف القياس وانت تسوق.",
            hasNotificationPermission()
        ) { requestNotificationPermission() })
        root.addView(button("فتح إعدادات التطبيق بالهاتف") { openAppSettings() })
        if (!isGpsProviderOn()) {
            root.addView(hint("GPS الهاتف مطفي حالياً، والسرعة ما تنقاس بدونه."))
            root.addView(button("فتح إعدادات الموقع بالهاتف") { openLocationSettings() })
        }
        setContentView(scroll(root))
    }

    private fun showGroupAlerts() {
        screen = "group_alerts"
        val root = column()
        groupHeader(root, "🔔 التنبيهات والرحلة")

        root.addView(switchRow(
            "تنبيه تجاوز السرعة",
            "من تتجاوز الحد اللي تختاره، الرقم يحمر بالويدجت وبالشاشة الكاملة.",
            Prefs.overspeedOn(this)
        ) { value ->
            Prefs.setOverspeedOn(this, value)
            showGroupAlerts()
        })
        val limitLabel = text("حد التنبيه: ${Prefs.overspeedLimit(this)} كم/ساعة", 16f, bold = true)
            .apply { setPadding(0, dp(14), 0, 0) }
        root.addView(limitLabel)
        val seek = SeekBar(this).apply {
            max = 20 // 60..160 in steps of 5
            progress = (Prefs.overspeedLimit(this@MainActivity) - 60) / 5
            isEnabled = Prefs.overspeedOn(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    limitLabel.text = "حد التنبيه: ${60 + progress * 5} كم/ساعة"
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {
                    Prefs.setOverspeedLimit(this@MainActivity, 60 + (bar?.progress ?: 8) * 5)
                }
            })
        }
        root.addView(seek)
        root.addView(switchRow(
            "اهتزاز عند التجاوز",
            "يهتز الهاتف مرة من تتجاوز، وبعدها تهدئة 15 ثانية قبل ما يهتز مرة ثانية.",
            Prefs.overspeedVibrate(this)
        ) { value -> Prefs.setOverspeedVibrate(this, value) })

        root.addView(switchRow(
            "أعلى سرعة ومسافة الرحلة والمتوسط",
            "تبين بالويدجت بالحجم المتوسط والكبير بس، حتى الصغير يبقى نظيف.",
            Prefs.tripStatsOn(this)
        ) { value ->
            Prefs.setTripStatsOn(this, value)
            SpeedWidgetProvider.updateAll(this)
        })
        root.addView(hint(
            "رحلتك الحالية: أعلى سرعة ${SpeedState.maxKmh.roundToInt()} كم/ساعة، " +
                "المسافة ${formatDistance(SpeedState.distanceM)}، " +
                "المتوسط ${SpeedState.averageKmh.roundToInt()} كم/ساعة."
        ))
        root.addView(button("تصفير الرحلة") {
            Prefs.resetTrip(this)
            SpeedState.maxKmh = 0f
            SpeedState.distanceM = 0f
            SpeedState.movingSeconds = 0f
            SpeedWidgetProvider.updateAll(this)
            Toast.makeText(this, "تصفّرت الرحلة", Toast.LENGTH_SHORT).show()
            showGroupAlerts()
        })

        root.addView(switchRow(
            "إيقاف تلقائي بعد الوقوف",
            "إذا وكفت السيارة المدة المختارة، القياس يوكف وحده حتى ما يصرف بطارية. " +
                "بالوضع الدائم الذكي يرجع يتحسس الحركة بدل ما يوكف نهائياً.",
            Prefs.autoStopOn(this)
        ) { value ->
            Prefs.setAutoStopOn(this, value)
            showGroupAlerts()
        })
        root.addView(sectionLabel("مدة الوقوف قبل الإيقاف"))
        root.addView(choiceRow(
            listOf("دقيقة" to 1, "3 دقائق" to 3, "5 دقائق" to 5, "10 دقائق" to 10, "15 دقيقة" to 15),
            Prefs.autoStopMinutes(this)
        ) { value ->
            Prefs.setAutoStopMinutes(this, value)
            showGroupAlerts()
        })
        setContentView(scroll(root))
    }

    private fun showGroupScreen() {
        screen = "group_screen"
        val root = column()
        groupHeader(root, "🖥 الشاشة الكاملة وHUD")
        root.addView(button("فتح عداد الشاشة الكاملة") { showFullscreen() })
        root.addView(hint("عداد بقوس يملي الشاشة، ويشتغل بالطول وبالعرض. اضغط ✕ أو زر الرجوع حتى تطلع."))
        root.addView(button("فتح وضع HUD") { showHud() })
        root.addView(hint(
            "رقم معكوس على شاشة سودة: خلي الهاتف على الداشبورد بالليل وراح يبين الرقم " +
                "منعكس على الجام الأمامي كدامك. السطوع يصير أعلى شي بهذا الوضع."
        ))
        root.addView(switchRow(
            "الشاشة تبقى مشتغلة",
            "بالشاشة الكاملة وHUD الشاشة ما تنطفي وانت تسوق. طفيه إذا تريد توفر بطارية.",
            Prefs.keepScreenOn(this)
        ) { value -> Prefs.setKeepScreenOn(this, value) })
        if (!SpeedState.running) {
            root.addView(hint("القياس واكف حالياً، شغّله من الشاشة الرئيسية أو بضغطة على الويدجت حتى تبين السرعة."))
        }
        setContentView(scroll(root))
    }

    private fun showGroupUpdates() {
        screen = "group_updates"
        val root = column()
        groupHeader(root, "🔄 التحديثات والمشاركة")
        root.addView(switchRow(
            "فحص التحديثات تلقائياً",
            "من تفتح التطبيق يفحص أكو إصدار جديد. التنزيل والتثبيت يبقون بضغطتك.",
            Prefs.autoUpdateCheck(this)
        ) { value -> Prefs.setAutoUpdateCheck(this, value) })
        addUpdateSection(root)
        root.addView(button("مشاركة التطبيق (ملف APK)") { shareApk() })
        root.addView(hint("يرسل ملف التطبيق نفسه وحده، بدون رابط وبدون نص وياه."))
        root.addView(hint(
            "الخصوصية: موقعك وسرعتك يبقون بهذا الهاتف وما يغادرونه أبداً. " +
                "الإنترنت يُستخدم بس لفحص وتنزيل التحديثات من GitHub."
        ))
        setContentView(scroll(root))
    }

    private fun showHowto() {
        screen = "howto"
        leaveImmersive()
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val root = column()
        root.addView(text("📖 شلون أستعمله؟", 26f, bold = true))
        val steps = listOf(
            "1. إضافة الويدجت" to
                "اضغط «إضافة الويدجت للشاشة الرئيسية» بالشاشة الرئيسية، أو اضغط مطولاً على " +
                "الشاشة الرئيسية ← ويدجت ← سرعتي واسحبه لمكانه.",
            "2. تصغيره وتكبيره" to
                "اضغط على الويدجت مطولاً واسحب من الزوايا أو الجوانب. يصغر لحد شريط صغير " +
                "بيه الرقم بس، ويكبر لحد ما يملي مساحة كبيرة ويبين أعلى سرعة والمسافة " +
                "والبوصلة. الرقم يكبر ويصغر ويا الحجم وحده.",
            "3. التشغيل بضغطة" to
                "اضغط الويدجت مرة يبدي يقيس، واضغطه مرة ثانية يوكف. ما تحتاج تفتح التطبيق " +
                "كل مرة، ويبقى شغال حتى لو سديته. النقطة الخضرة معناها دا يقيس، " +
                "والكهرمانية معناها يتحسس الحركة بالوضع الدائم الذكي.",
            "4. علامة المسنن" to
                "الزاوية الفوك بيها علامة إعدادات، اضغطها تفتح إعدادات التطبيق: الشكل، " +
                "وضع التشغيل، تنبيه التجاوز، وغيرها، وكل ميزة إلها زرها المستقل.",
            "5. أول مرة بس" to
                "اسمح بالموقع الدقيق من يطلبها، لأن السرعة تنقاس من GPS. موقعك يبقى " +
                "بهاتفك وما يروح لأي مكان، والنت بس للتحديثات."
        )
        for ((title, body) in steps) {
            root.addView(text(title, 18f, bold = true).apply {
                setPadding(0, dp(18), 0, dp(4))
            })
            root.addView(text(body, 16f))
        }
        setContentView(scroll(root))
    }

    // ---------- fullscreen gauge and HUD ----------

    private fun enterImmersive() {
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
        if (Prefs.keepScreenOn(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun leaveImmersive() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val attrs = window.attributes
        if (attrs.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
            attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = attrs
        }
    }

    private fun closeButton(): Button = Button(this).apply {
        text = "✕"
        textSize = 18f
        setTextColor(Color.WHITE)
        background = rounded(Color.argb(90, 255, 255, 255), dp(24))
        layoutParams = FrameLayout.LayoutParams(dp(52), dp(52)).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = dp(14)
            marginEnd = dp(14)
        }
        setOnClickListener { showHome() }
    }

    private fun showFullscreen() {
        screen = "fullscreen"
        enterImmersive()
        val frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val image = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_XY
        }
        fullscreenImage = image
        frame.addView(image)
        frame.addView(closeButton())
        setContentView(frame)
        refreshLiveViews()
    }

    private fun showHud() {
        screen = "hud"
        enterImmersive()
        val attrs = window.attributes
        attrs.screenBrightness = 1f
        window.attributes = attrs
        val frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        // Mirrored horizontally so the reflection on the windscreen
        // reads the right way round.
        val speed = text("--", 140f, bold = true).apply {
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            scaleX = -1f
        }
        hudSpeedView = speed
        column.addView(speed)
        column.addView(text("كم / ساعة", 24f).apply {
            setTextColor(Color.rgb(180, 195, 210))
            gravity = Gravity.CENTER
            scaleX = -1f
        })
        frame.addView(column)
        frame.addView(closeButton())
        setContentView(frame)
        refreshLiveViews()
    }

    // ---------- permissions ----------

    private fun hasFineLocation(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestLocationPermission() {
        requestPermissions(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ),
            REQUEST_LOCATION
        )
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS
            )
        }
    }

    private fun isGpsProviderOn(): Boolean = try {
        (getSystemService(Context.LOCATION_SERVICE) as LocationManager)
            .isProviderEnabled(LocationManager.GPS_PROVIDER)
    } catch (e: Exception) {
        true
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            Toast.makeText(this, "افتح الإعدادات ← التطبيقات ← سرعتي", Toast.LENGTH_LONG).show()
        }
    }

    private fun openLocationSettings() {
        try {
            startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        } catch (e: Exception) {
            Toast.makeText(this, "افتح الإعدادات ← الموقع وشغّله", Toast.LENGTH_LONG).show()
        }
    }

    private fun permissionRow(
        title: String,
        description: String,
        granted: Boolean,
        onRequest: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(text(
            title + if (granted) "  ✓ مفعّل" else "  ✕ مو مفعّل", 17f, bold = true
        ).apply { setTextColor(if (granted) GREEN else RED) })
        texts.addView(text(description, 14f).apply { setTextColor(GRAY) })
        row.addView(texts)
        if (!granted) {
            row.addView(Button(this).apply {
                text = "تفعيل"
                textSize = 15f
                setOnClickListener { onRequest() }
            })
        }
        return row
    }

    private fun formatDistance(meters: Float): String =
        if (meters < 1000f) "${meters.roundToInt()} م"
        else String.format(java.util.Locale.US, "%.1f كم", meters / 1000f)

    // ---------- sharing the app itself ----------

    /** Sends the installed APK alone: no link and no text with it. */
    private fun shareApk() {
        Toast.makeText(this, "دا أجهّز ملف التطبيق…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val source = File(applicationInfo.sourceDir)
                val dir = File(filesDir, "shared").apply { mkdirs() }
                val copy = File(dir, "SpeedWidget.apk")
                source.inputStream().use { input ->
                    FileOutputStream(copy).use { output -> input.copyTo(output) }
                }
                runOnUiThread {
                    val uri = Uri.parse(
                        "content://com.speedwidget.updateprovider/shared/SpeedWidget.apk"
                    )
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/vnd.android.package-archive"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, null))
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(
                        this, "ما كدرت أجهّز ملف التطبيق للمشاركة", Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    // ---------- in-app updates ----------
    // Checks GitHub releases for Ahmadeyad4/speed-widget, picks the
    // newest by publish date, and downloads SpeedWidget.apk inside
    // the app with real pause/resume: the partial file stays in
    // filesDir and resume sends a Range request continuing from the
    // saved byte count. Internet is used only for this; location
    // never leaves the device. The serial number (versionCode)
    // grows with every release and the signing key is fixed, so the
    // update installs over the old version with no uninstall.

    private fun installedVersionCode(): Long = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (e: Exception) {
        0L
    }

    private fun installedVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    private fun updateDir(): File = File(filesDir, "updates").apply { mkdirs() }

    private fun partialFile(number: Long): File =
        File(updateDir(), "SpeedWidget-v$number.apk.part")

    private fun completeFile(number: Long): File =
        File(updateDir(), "SpeedWidget-v$number.apk")

    private fun updatePrefs() =
        getSharedPreferences("speedwidget_updates", Context.MODE_PRIVATE)

    private fun addUpdateSection(root: LinearLayout) {
        root.addView(text(
            "الرقم التسلسلي الحالي: v${installedVersionName()} " +
                "(تسلسلي ${installedVersionCode()})",
            15f
        ).apply { setPadding(0, dp(14), 0, 0) })
        root.addView(text(
            "التحديث يثبت فوق النسخة الحالية بدون حذف، وإعداداتك ورحلتك تبقى.",
            13f
        ).apply {
            setTextColor(GRAY)
            setPadding(0, dp(4), 0, 0)
        })
        val status = text(lastUpdateStatus, 15f).apply {
            setTextColor(GREEN)
            setPadding(0, dp(8), 0, 0)
            visibility = if (lastUpdateStatus.isEmpty()) View.GONE else View.VISIBLE
        }
        updateStatusView = status
        root.addView(status)
        val progress = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        updateProgressView = progress
        root.addView(progress)
        checkUpdateBtn = button("التحقق من التحديثات") { checkForUpdate(silent = false) }
        root.addView(checkUpdateBtn)
        downloadUpdateBtn = button("تنزيل التحديث") { startDownload() }
        root.addView(downloadUpdateBtn)
        pauseUpdateBtn = button("إيقاف مؤقت") { pauseDownload() }
        root.addView(pauseUpdateBtn)
        installUpdateBtn = button("تثبيت التحديث") { installDownloadedUpdate() }
        root.addView(installUpdateBtn)
        restoreSavedUpdate()
        refreshUpdateButtons()
    }

    /** After reopening the app, surface a saved partial/complete download. */
    private fun restoreSavedUpdate() {
        if (latestTag != null) return
        val prefs = updatePrefs()
        val number = prefs.getLong("number", 0L)
        if (number <= installedVersionCode()) return
        val tag = prefs.getString("tag", null) ?: return
        val url = prefs.getString("url", null) ?: return
        latestTag = tag
        latestNumber = number
        latestApkUrl = url
        latestApkSize = prefs.getLong("size", -1L)
        val complete = completeFile(number)
        val partial = partialFile(number)
        when {
            complete.exists() && complete.length() > 0 ->
                setUpdateStatus("التحديث $tag منزّل وجاهز. اضغط «تثبيت التحديث».")
            partial.exists() && partial.length() > 0 ->
                setUpdateStatus(
                    "عندك تنزيل موقّف للتحديث $tag (${percentOf(partial.length())}٪). " +
                        "اضغط «استمرار التنزيل» ويكمل من حيث وقف."
                )
            else ->
                setUpdateStatus("اكو تحديث جديد: $tag (رقمك التسلسلي الحالي ${installedVersionCode()})")
        }
    }

    private fun percentOf(done: Long): Int =
        if (latestApkSize > 0) (done * 100 / latestApkSize).toInt().coerceIn(0, 100) else 0

    private fun setUpdateStatus(s: String) {
        lastUpdateStatus = s
        updateStatusView?.apply {
            text = s
            visibility = View.VISIBLE
        }
    }

    private fun refreshUpdateButtons() {
        val number = latestNumber
        val hasUpdate = latestApkUrl != null && number > installedVersionCode()
        val complete = hasUpdate && completeFile(number).let { it.exists() && it.length() > 0 }
        val partialBytes = if (hasUpdate) partialFile(number).length() else 0L
        checkUpdateBtn?.isEnabled = !checkingUpdate && !downloading
        downloadUpdateBtn?.apply {
            visibility = if (hasUpdate && !complete && !downloading) View.VISIBLE else View.GONE
            text = if (partialBytes > 0) "استمرار التنزيل" else "تنزيل التحديث"
        }
        pauseUpdateBtn?.visibility = if (downloading) View.VISIBLE else View.GONE
        installUpdateBtn?.visibility = if (complete && !downloading) View.VISIBLE else View.GONE
        updateProgressView?.apply {
            when {
                downloading -> {
                    visibility = View.VISIBLE
                    progress = percentOf(partialBytes)
                }
                hasUpdate && !complete && partialBytes > 0 -> {
                    visibility = View.VISIBLE
                    progress = percentOf(partialBytes)
                }
                else -> visibility = View.GONE
            }
        }
    }

    private fun checkForUpdate(silent: Boolean) {
        if (checkingUpdate || downloading) return
        checkingUpdate = true
        refreshUpdateButtons()
        if (!silent) setUpdateStatus("دا أفحص أكو تحديث جديد…")
        Thread {
            try {
                val conn = (URL(RELEASES_API).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 15000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "SpeedWidget")
                }
                if (conn.responseCode != 200) throw Exception("HTTP " + conn.responseCode)
                val json = conn.inputStream.bufferedReader().use { it.readText() }
                val releases = JSONArray(json)
                // Newest by publish date among releases that actually
                // carry the APK, so an old numbering scheme left in
                // the list can never be offered as new.
                var bestTag: String? = null
                var bestPublished = ""
                var bestUrl: String? = null
                var bestSize = -1L
                for (i in 0 until releases.length()) {
                    val release = releases.getJSONObject(i)
                    if (release.optBoolean("draft")) continue
                    val published = release.optString("published_at")
                    if (published <= bestPublished) continue
                    val assets = release.optJSONArray("assets") ?: continue
                    for (j in 0 until assets.length()) {
                        val asset = assets.getJSONObject(j)
                        if (asset.optString("name") == "SpeedWidget.apk") {
                            bestTag = release.optString("tag_name")
                            bestPublished = published
                            bestUrl = asset.optString("browser_download_url")
                            bestSize = asset.optLong("size", -1L)
                            break
                        }
                    }
                }
                val tag = bestTag
                val apkUrl = bestUrl
                val apkSize = bestSize
                val number = tag?.filter { it.isDigit() }?.toLongOrNull() ?: 0L
                val current = installedVersionCode()
                runOnUiThread {
                    checkingUpdate = false
                    when {
                        tag == null || apkUrl == null -> {
                            if (!silent) {
                                setUpdateStatus("ما لكيت ملف التثبيت بالإصدارات، جرّب بعد شوية.")
                            }
                        }
                        number > current -> {
                            if (number != latestNumber) {
                                updateDir().listFiles()?.forEach { f ->
                                    if (f.name != partialFile(number).name &&
                                        f.name != completeFile(number).name
                                    ) f.delete()
                                }
                            }
                            val isNew = latestTag != tag
                            latestTag = tag
                            latestNumber = number
                            latestApkUrl = apkUrl
                            latestApkSize = apkSize
                            updatePrefs().edit()
                                .putString("tag", tag)
                                .putLong("number", number)
                                .putString("url", apkUrl)
                                .putLong("size", apkSize)
                                .apply()
                            val complete = completeFile(number)
                            val partial = partialFile(number)
                            when {
                                complete.exists() && complete.length() > 0 ->
                                    setUpdateStatus("التحديث $tag منزّل وجاهز. اضغط «تثبيت التحديث».")
                                partial.exists() && partial.length() > 0 ->
                                    setUpdateStatus(
                                        "اكو تحديث جديد: $tag، وعندك جزء منزّل منه " +
                                            "(${percentOf(partial.length())}٪). اضغط «استمرار التنزيل»."
                                    )
                                else ->
                                    setUpdateStatus(
                                        "اكو تحديث جديد: $tag (رقمك التسلسلي الحالي $current). " +
                                            "اضغط «تنزيل التحديث»."
                                    )
                            }
                            if (silent && isNew) {
                                Toast.makeText(
                                    this,
                                    "اكو تحديث جديد لسرعتي: $tag، من الإعدادات ← التحديثات والمشاركة",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        else -> {
                            latestTag = null
                            latestNumber = 0L
                            latestApkUrl = null
                            if (!silent) {
                                setUpdateStatus("أنت على أحدث إصدار ✓ (الرقم التسلسلي $current)")
                            }
                        }
                    }
                    refreshUpdateButtons()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    checkingUpdate = false
                    if (!silent) {
                        setUpdateStatus("ما كدرت أفحص التحديث. تأكد أكو إنترنت وجرّب مرة ثانية.")
                    }
                    refreshUpdateButtons()
                }
            }
        }.start()
    }

    private fun startDownload() {
        val url = latestApkUrl ?: return
        val number = latestNumber
        if (downloading || number <= 0L) return
        downloading = true
        pauseRequested = false
        refreshUpdateButtons()
        Thread {
            val partial = partialFile(number)
            var done = if (partial.exists()) partial.length() else 0L
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "SpeedWidget")
                    if (done > 0) setRequestProperty("Range", "bytes=$done-")
                }
                downloadConn = conn
                val code = conn.responseCode
                when {
                    code == 206 -> Unit // resuming from the saved byte count
                    code == 200 -> done = 0L // server ignored Range: start over
                    code == 416 && latestApkSize > 0 && done >= latestApkSize -> {
                        finishDownload(number)
                        return@Thread
                    }
                    else -> throw Exception("HTTP $code")
                }
                val total = when {
                    latestApkSize > 0 -> latestApkSize
                    code == 206 && conn.contentLengthLong > 0 -> done + conn.contentLengthLong
                    else -> conn.contentLengthLong
                }
                if (total > 0) latestApkSize = total
                runOnUiThread {
                    setUpdateStatus(
                        "دا أنزّل التحديث ${latestTag ?: ""}… ${percentOf(done)}٪"
                    )
                    refreshUpdateButtons()
                }
                conn.inputStream.use { input ->
                    FileOutputStream(partial, done > 0).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            if (pauseRequested) {
                                output.flush()
                                runOnUiThread {
                                    downloading = false
                                    setUpdateStatus(
                                        "توقف التنزيل مؤقتاً عند ${percentOf(done)}٪. " +
                                            "الجزء المنزّل محفوظ، واضغط «استمرار التنزيل» متى ما تريد."
                                    )
                                    refreshUpdateButtons()
                                }
                                return@Thread
                            }
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            done += read
                            val snapshot = done
                            runOnUiThread {
                                updateProgressView?.progress = percentOf(snapshot)
                                setUpdateStatus(
                                    "دا أنزّل التحديث ${latestTag ?: ""}… ${percentOf(snapshot)}٪"
                                )
                            }
                        }
                        output.flush()
                    }
                }
                if (total > 0 && done != total) {
                    // Connection dropped mid-download: keep the partial.
                    runOnUiThread {
                        downloading = false
                        setUpdateStatus(
                            "انقطع التنزيل عند ${percentOf(done)}٪. الجزء المنزّل محفوظ، " +
                                "تأكد من النت واضغط «استمرار التنزيل» ويكمل من حيث وقف."
                        )
                        refreshUpdateButtons()
                    }
                    return@Thread
                }
                finishDownload(number)
            } catch (e: Exception) {
                runOnUiThread {
                    downloading = false
                    val saved = if (partial.exists()) partial.length() else 0L
                    setUpdateStatus(
                        if (pauseRequested)
                            "توقف التنزيل مؤقتاً عند ${percentOf(saved)}٪. " +
                                "الجزء المنزّل محفوظ، واضغط «استمرار التنزيل» متى ما تريد."
                        else if (saved > 0)
                            "انقطع التنزيل عند ${percentOf(saved)}٪. الجزء المنزّل محفوظ، " +
                                "تأكد من النت واضغط «استمرار التنزيل» ويكمل من حيث وقف."
                        else
                            "ما بدأ التنزيل. تأكد أكو إنترنت وجرّب مرة ثانية."
                    )
                    refreshUpdateButtons()
                }
            }
        }.start()
    }

    private fun finishDownload(number: Long) {
        val partial = partialFile(number)
        val complete = completeFile(number)
        if (complete.exists()) complete.delete()
        if (!partial.renameTo(complete)) {
            partial.copyTo(complete, overwrite = true)
            partial.delete()
        }
        runOnUiThread {
            downloading = false
            setUpdateStatus(
                "نزل التحديث ${latestTag ?: ""} كاملاً ✓ اضغط «تثبيت التحديث»، " +
                    "يثبت فوق النسخة الحالية بدون حذف وإعداداتك تبقى."
            )
            refreshUpdateButtons()
        }
    }

    private fun pauseDownload() {
        if (!downloading) return
        pauseRequested = true
        setUpdateStatus("دا أوقف التنزيل…")
        // Unblock a stalled read so the pause takes effect at once;
        // the partial file keeps every byte already written.
        try {
            downloadConn?.disconnect()
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun canInstallPackages(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            packageManager.canRequestPackageInstalls()

    private fun installDownloadedUpdate() {
        if (canInstallPackages()) {
            openInstaller()
            return
        }
        pendingInstall = true
        expectingExternal = true
        setUpdateStatus(
            "حتى يثبّت التحديث، اسمح لسرعتي بتثبيت التطبيقات من الشاشة اللي راح تفتح، وبعدها ارجع هنا."
        )
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            pendingInstall = false
            expectingExternal = false
            Toast.makeText(
                this,
                "افتح الإعدادات ← التطبيقات ← سرعتي ← تثبيت تطبيقات غير معروفة ← سماح، وبعدها اضغط «تثبيت التحديث» مرة ثانية.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun openInstaller() {
        val file = completeFile(latestNumber)
        if (!file.exists() || file.length() == 0L) {
            setUpdateStatus("ملف التحديث ما موجود، اضغط «التحقق من التحديثات» ونزّله من جديد.")
            refreshUpdateButtons()
            return
        }
        try {
            expectingExternal = true
            val uri = Uri.parse(
                "content://com.speedwidget.updateprovider/updates/${file.name}"
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            expectingExternal = false
            Toast.makeText(this, "ما كدرت أفتح التثبيت: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ---------- small UI helpers ----------

    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        setPadding(dp(20), dp(24), dp(20), dp(24))
    }

    private fun scroll(content: View): ScrollView = ScrollView(this).apply {
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        addView(content)
    }

    private fun text(s: String, size: Float, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = s
            textSize = size
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun hint(s: String): TextView = text(s, 14f).apply {
        setTextColor(GRAY)
        setPadding(0, dp(8), 0, 0)
    }

    private fun sectionLabel(s: String): TextView = text(s, 17f, bold = true).apply {
        setPadding(0, dp(20), 0, dp(6))
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 17f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnClickListener { onClick() }
        }

    private fun groupButton(
        icon: String,
        title: String,
        description: String,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.WHITE, dp(16))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        row.addView(text(icon, 26f).apply { setPadding(dp(6), 0, dp(14), 0) })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(text(title, 19f, bold = true))
        texts.addView(text(description, 14f).apply { setTextColor(GRAY) })
        row.addView(texts)
        row.addView(text("‹", 26f).apply { setTextColor(GRAY) })
        return row
    }

    private fun switchRow(
        title: String,
        description: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, 0)
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(text(title, 17f, bold = true))
        texts.addView(text(description, 14f).apply { setTextColor(GRAY) })
        row.addView(texts)
        row.addView(Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, value -> onChange(value) }
        })
        return row
    }

    private fun choiceRow(
        options: List<Pair<String, Int>>,
        selected: Int,
        onPick: (Int) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        for ((label, value) in options) {
            val isSelected = value == selected
            row.addView(Button(this).apply {
                text = label
                textSize = 15f
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(4); marginEnd = dp(4) }
                if (isSelected) {
                    background = rounded(DARK, dp(12))
                    setTextColor(Color.WHITE)
                }
                setOnClickListener { onPick(value) }
            })
        }
        return row
    }

    private fun rounded(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius.toFloat()
            setColor(color)
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_OPEN_SETTINGS = "open_settings"
        private const val REQUEST_LOCATION = 2001
        private const val REQUEST_NOTIFICATIONS = 2002
        private const val RELEASES_API =
            "https://api.github.com/repos/Ahmadeyad4/speed-widget/releases?per_page=100"
        private val DARK = Color.rgb(16, 20, 24)
        private val GRAY = Color.rgb(95, 108, 120)
        private val GREEN = Color.rgb(30, 140, 80)
        private val RED = Color.rgb(200, 50, 55)
    }
}
