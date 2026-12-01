package com.example.overlay

import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.Spanned
import android.text.TextWatcher
import android.util.TypedValue
import android.view.ActionMode
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.view.ContentInfoCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.data.repository.PrayerName
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class BlockOverlayManager(
    context: Context,
) {
    private val appContext: Context = context.applicationContext
    private val windowManager: WindowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var overlayScope: CoroutineScope? = null
    private var blockCountdownJob: Job? = null
    private var emergencyCountdownJob: Job? = null

    private var rootView: FrameLayout? = null
    private var mainPanelContainer: LinearLayout? = null
    private var emergencyPanelContainer: LinearLayout? = null

    private var badgeView: TextView? = null
    private var prayerTitleText: TextView? = null
    private var reminderSubtitleText: TextView? = null
    private var countdownValueText: TextView? = null
    private var reasonInput: NoPasteEditText? = null
    private var pasteWarningText: TextView? = null
    private var charCounterText: TextView? = null
    private var unlockEmergencyButton: Button? = null

    private var activePrayer: PrayerName? = null
    private var blockEndEpochMillis: Long = 0L
    private var isTestPreviewMode: Boolean = false
    private var isEmergencyPanelVisible: Boolean = false
    private var emergencyCountdownRemainingSeconds: Int = EMERGENCY_COUNTDOWN_SECONDS
    private var lastShownElapsedRealtime: Long = 0L
    private var isExpectedDetach: Boolean = false
    private var backInvokedCallbackApi33: Any? = null

    private var onEmergencyGrantedCallback: ((String) -> Unit)? = null
    private var onBlockExpiredCallback: (() -> Unit)? = null
    private var onTestDismissedCallback: (() -> Unit)? = null
    private var onUnexpectedDetachCallback: (() -> Unit)? = null

    var isShowing: Boolean = false
        private set

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    fun isAttachedAndShowing(): Boolean = isShowing && rootView?.isAttachedToWindow == true

    fun reapplyImmersiveAndFocus() {
        val currentRoot = rootView ?: return
        if (!isShowing || !currentRoot.isAttachedToWindow) return
        applyImmersiveSystemBars(currentRoot)
        if (!isEmergencyPanelVisible && !currentRoot.hasFocus()) {
            currentRoot.requestFocus()
        }
    }

    fun isWithinHideCooldown(
        nowElapsedRealtime: Long = SystemClock.elapsedRealtime(),
    ): Boolean = isShowing && (nowElapsedRealtime - lastShownElapsedRealtime) < HIDE_COOLDOWN_MILLIS

    /**
     * Menampilkan layar kunci total penuh (menutupi seluruh layar termasuk status bar,
     * navigation bar, dan taskbar tablet) secara idempotent di level System Overlay
     * menggunakan [WindowManager] dari `applicationContext`.
     *
     * Jika [isShowing] sudah true dan view masih terpasang di window (`isAttachedToWindow`),
     * tidak pernah menghapus atau menambah ulang view ke [WindowManager] — cukup memperbarui
     * teks dan hitung mundur secara in-place sehingga 100% bebas kedap-kedip.
     */
    fun showOverlay(
        prayer: PrayerName,
        blockEndEpochMillis: Long,
        onEmergencyGranted: (reason: String) -> Unit,
        onBlockExpired: () -> Unit,
        isTestPreview: Boolean = false,
        onTestDismissed: (() -> Unit)? = null,
        onUnexpectedDetach: (() -> Unit)? = null,
    ) {
        if (!canDrawOverlays()) return

        this.activePrayer = prayer
        this.blockEndEpochMillis = blockEndEpochMillis
        this.isTestPreviewMode = isTestPreview
        this.onEmergencyGrantedCallback = onEmergencyGranted
        this.onBlockExpiredCallback = onBlockExpired
        this.onTestDismissedCallback = onTestDismissed
        this.onUnexpectedDetachCallback = onUnexpectedDetach

        val existingRoot = rootView
        if (isShowing && existingRoot != null && existingRoot.isAttachedToWindow) {
            badgeView?.text = if (isTestPreview) {
                "MODE TES • KUNCI TOTAL"
            } else {
                "SHALATGUARD • MODE KUNCI TOTAL"
            }
            prayerTitleText?.text = "Waktu ${prayer.displayName}"
            reminderSubtitleText?.text = buildReminderMessage(prayer)
            updateMainCountdownDisplay()
            reapplyImmersiveAndFocus()
            return
        }

        if (existingRoot != null) {
            isExpectedDetach = true
            removeViewSafely(existingRoot)
            cleanupState()
        }

        val isDark = isSystemInDarkMode()
        isExpectedDetach = false
        isEmergencyPanelVisible = false
        emergencyCountdownRemainingSeconds = EMERGENCY_COUNTDOWN_SECONDS
        overlayScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        val palette = if (isDark) OverlayPalette.DARK else OverlayPalette.LIGHT
        val createdRoot = buildOverlayView(
            prayer = prayer,
            palette = palette,
            isTestPreview = isTestPreview,
        )
        rootView = createdRoot

        val params = createFullScreenLockParams()
        try {
            windowManager.addView(createdRoot, params)
            isShowing = true
            lastShownElapsedRealtime = SystemClock.elapsedRealtime()
            applyImmersiveSystemBars(createdRoot)
            createdRoot.requestFocus()
            startBlockCountdown()
        } catch (_: WindowManager.BadTokenException) {
            cleanupState()
        } catch (_: SecurityException) {
            cleanupState()
        } catch (_: IllegalStateException) {
            cleanupState()
        }
    }

    /**
     * Alias kompatibel untuk [showOverlay].
     */
    fun show(
        prayer: PrayerName,
        blockEndEpochMillis: Long,
        onEmergencyGranted: (reason: String) -> Unit,
        onBlockExpired: () -> Unit,
        isTestPreview: Boolean = false,
        onTestDismissed: (() -> Unit)? = null,
    ) {
        showOverlay(
            prayer = prayer,
            blockEndEpochMillis = blockEndEpochMillis,
            onEmergencyGranted = onEmergencyGranted,
            onBlockExpired = onBlockExpired,
            isTestPreview = isTestPreview,
            onTestDismissed = onTestDismissed,
        )
    }

    /**
     * Menutup layar kunci total.
     * Dalam Mode Kunci Total, fungsi ini hanya dipanggil saat:
     * 1. Masa blokir berakhir.
     * 2. Pengguna menyelesaikan alur Akses Darurat.
     * 3. Ada panggilan telepon masuk/aktif (ditutup sementara lalu muncul kembali setelah telepon selesai).
     */
    fun hideOverlay(force: Boolean = true): Boolean {
        if (!isShowing && rootView == null) {
            return false
        }
        if (!force && isWithinHideCooldown()) {
            return false
        }

        hideKeyboard()
        isExpectedDetach = true
        val viewToRemove = rootView
        if (viewToRemove != null) {
            removeViewSafely(viewToRemove)
        }
        cleanupState()
        return true
    }

    fun hide() {
        hideOverlay(force = true)
    }

    private fun removeViewSafely(view: View) {
        try {
            if (view.isAttachedToWindow) {
                windowManager.removeViewImmediate(view)
            } else {
                windowManager.removeView(view)
            }
        } catch (_: IllegalArgumentException) {
            // View sudah terlepas dari WindowManager.
        } catch (_: IllegalStateException) {
            // Window sudah tidak aktif.
        }
    }

    private fun cleanupState() {
        blockCountdownJob?.cancel()
        blockCountdownJob = null
        emergencyCountdownJob?.cancel()
        emergencyCountdownJob = null
        overlayScope?.cancel()
        overlayScope = null

        rootView = null
        mainPanelContainer = null
        emergencyPanelContainer = null
        badgeView = null
        prayerTitleText = null
        reminderSubtitleText = null
        countdownValueText = null
        reasonInput = null
        pasteWarningText = null
        charCounterText = null
        unlockEmergencyButton = null
        isEmergencyPanelVisible = false
        isTestPreviewMode = false
        emergencyCountdownRemainingSeconds = EMERGENCY_COUNTDOWN_SECONDS
        isShowing = false
        isExpectedDetach = false
        backInvokedCallbackApi33 = null
        onUnexpectedDetachCallback = null
        lastShownElapsedRealtime = 0L
    }

    private fun createFullScreenLockParams(): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            buildFullScreenLockFlags(),
            PixelFormat.OPAQUE,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Menutup seluruh area layar fisik termasuk taskbar & navigation bar tablet.
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveSystemBars(targetView: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            targetView.windowInsetsController?.let { controller ->
                controller.hide(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
                )
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            targetView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    private fun buildOverlayView(
        prayer: PrayerName,
        palette: OverlayPalette,
        isTestPreview: Boolean,
    ): FrameLayout {
        val container = object : FrameLayout(appContext) {
            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                applyImmersiveSystemBars(this)
                requestFocus()
                requestFocusFromTouch()
                registerBackInvokedBlockerIfSupported(this)
            }

            override fun onDetachedFromWindow() {
                unregisterBackInvokedBlockerIfSupported(this)
                super.onDetachedFromWindow()
                if (!isExpectedDetach && isShowing) {
                    val detachCallback = onUnexpectedDetachCallback
                    isShowing = false
                    this@BlockOverlayManager.rootView = null
                    detachCallback?.invoke()
                }
            }

            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) {
                    applyImmersiveSystemBars(this)
                } else if (isShowing && !isExpectedDetach) {
                    postDelayed({
                        if (isShowing && !isExpectedDetach) {
                            if (isAttachedToWindow) {
                                applyImmersiveSystemBars(this)
                                if (!isEmergencyPanelVisible) {
                                    requestFocus()
                                }
                            } else {
                                onUnexpectedDetachCallback?.invoke()
                            }
                        }
                    }, FOCUS_RECOVERY_DELAY_MILLIS)
                }
            }

            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (shouldInterceptKeyCode(event.keyCode)) {
                    if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                        handleBackNavigationBlocked()
                    }
                    // Serap semua event tombol/gesture Back (DOWN maupun UP) agar overlay tidak pernah tertutup.
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(palette.background)
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setOnKeyListener { _, keyCode, event ->
                if (shouldInterceptKeyCode(keyCode)) {
                    if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                        handleBackNavigationBlocked()
                    }
                    true
                } else {
                    false
                }
            }
        }

        val scrollView = ScrollView(appContext).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        val baseHorizontalPadding = dp(24)
        val baseTopPadding = dp(52)
        val baseBottomPadding = dp(40)
        val centerHost = FrameLayout(appContext).apply {
            setPadding(baseHorizontalPadding, baseTopPadding, baseHorizontalPadding, baseBottomPadding)
        }

        ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            centerHost.setPadding(
                baseHorizontalPadding,
                baseTopPadding,
                baseHorizontalPadding,
                baseBottomPadding + imeBottom,
            )
            insets
        }

        val mainPanel = buildMainBlockerPanel(prayer, palette, isTestPreview)
        val emergencyPanel = buildEmergencyAccessPanel(palette).apply {
            visibility = View.GONE
        }

        mainPanelContainer = mainPanel
        emergencyPanelContainer = emergencyPanel

        centerHost.addView(
            mainPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        centerHost.addView(
            emergencyPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        scrollView.addView(
            centerHost,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        container.addView(
            scrollView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        return container
    }

    private fun buildMainBlockerPanel(
        prayer: PrayerName,
        palette: OverlayPalette,
        isTestPreview: Boolean,
    ): LinearLayout {
        val maxContentWidthPx = minOf(
            appContext.resources.displayMetrics.widthPixels - dp(48),
            dp(MAX_CONTENT_WIDTH_DP),
        )

        return LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                maxContentWidthPx,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )

            val badgeText = TextView(appContext).apply {
                text = if (isTestPreview) {
                    "MODE TES • KUNCI TOTAL"
                } else {
                    "SHALATGUARD • MODE KUNCI TOTAL"
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(palette.badgeText)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                letterSpacing = 0.08f
                setPadding(dp(14), dp(7), dp(14), dp(7))
                background = roundedBackground(palette.badgeSurface, dp(20).toFloat())
            }
            badgeView = badgeText
            addView(badgeText, wrapContentParams(bottomMarginDp = 26))

            val titleView = TextView(appContext).apply {
                text = "Waktu ${prayer.displayName}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
                setTextColor(palette.textPrimary)
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                gravity = Gravity.CENTER
            }
            prayerTitleText = titleView
            addView(titleView, wrapContentParams(bottomMarginDp = 12))

            val subtitleView = TextView(appContext).apply {
                text = buildReminderMessage(prayer)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                setTextColor(palette.textSecondary)
                gravity = Gravity.CENTER
                setLineSpacing(dp(4).toFloat(), 1f)
            }
            reminderSubtitleText = subtitleView
            addView(subtitleView, matchWidthParams(maxContentWidthPx, bottomMarginDp = 30))

            val timerCard = LinearLayout(appContext).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(24), dp(24), dp(24), dp(24))
                background = roundedBackground(
                    fillColor = palette.cardSurface,
                    radiusPx = dp(24).toFloat(),
                    strokeColor = palette.cardBorder,
                    strokeWidthPx = dp(1),
                )

                val timerLabel = TextView(appContext).apply {
                    text = "Sisa waktu blokir"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(palette.textSecondary)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                }
                addView(timerLabel, wrapContentParams(bottomMarginDp = 8))

                val timerValue = TextView(appContext).apply {
                    text = formatRemainingDuration(
                        (blockEndEpochMillis - System.currentTimeMillis()).coerceAtLeast(0L)
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 48f)
                    setTextColor(palette.accentPrimary)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    fontFeatureSettings = "tnum"
                }
                countdownValueText = timerValue
                addView(timerValue, wrapContentParams(bottomMarginDp = 6))

                val timerHint = TextView(appContext).apply {
                    text = "Layar otomatis terbuka kembali setelah durasi selesai"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setTextColor(palette.textSecondary)
                    gravity = Gravity.CENTER
                }
                addView(timerHint, wrapContentParams(topMarginDp = 4))
            }
            addView(timerCard, matchWidthParams(maxContentWidthPx, bottomMarginDp = 32))

            // Mode Kunci Total tidak memiliki tombol "Tutup Aplikasi" — hanya tombol kecil Akses Darurat.
            val emergencyLink = TextView(appContext).apply {
                text = "Akses Darurat"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(palette.textMuted)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                minHeight = dp(48)
                minWidth = dp(140)
                setPadding(dp(20), dp(12), dp(20), dp(12))
                background = roundedBackground(
                    fillColor = Color.TRANSPARENT,
                    radiusPx = dp(14).toFloat(),
                    strokeColor = palette.cardBorder,
                    strokeWidthPx = dp(1),
                )
                setOnClickListener {
                    openEmergencyPanel(palette)
                }
            }
            addView(emergencyLink, wrapContentParams(topMarginDp = 4))

            if (isTestPreview) {
                val closeSimulationButton = TextView(appContext).apply {
                    text = "Tutup Simulasi"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(palette.textSecondary)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    gravity = Gravity.CENTER
                    minHeight = dp(48)
                    minWidth = dp(140)
                    setPadding(dp(20), dp(12), dp(20), dp(12))
                    setOnClickListener {
                        val dismissedCallback = onTestDismissedCallback
                        hideOverlay(force = true)
                        dismissedCallback?.invoke()
                    }
                }
                addView(closeSimulationButton, wrapContentParams(topMarginDp = 12))

                val previewHint = TextView(appContext).apply {
                    text = "Mode Tes • Gesture Back & Home ditahan. Gunakan Tutup Simulasi atau Akses Darurat untuk keluar."
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(palette.textMuted)
                    gravity = Gravity.CENTER
                }
                addView(previewHint, matchWidthParams(maxContentWidthPx, topMarginDp = 8))
            }
        }
    }

    private fun buildEmergencyAccessPanel(palette: OverlayPalette): LinearLayout {
        val maxContentWidthPx = minOf(
            appContext.resources.displayMetrics.widthPixels - dp(48),
            dp(MAX_CONTENT_WIDTH_DP),
        )

        return LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(24), dp(22), dp(22))
            background = roundedBackground(
                fillColor = palette.cardSurface,
                radiusPx = dp(24).toFloat(),
                strokeColor = palette.cardBorder,
                strokeWidthPx = dp(1),
            )
            layoutParams = LinearLayout.LayoutParams(
                maxContentWidthPx,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )

            val title = TextView(appContext).apply {
                text = "Akses Darurat (5 Menit)"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTextColor(palette.textPrimary)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
            addView(title, wrapContentParams(bottomMarginDp = 8))

            val description = TextView(appContext).apply {
                text = "Ketik alasan darurat minimal $MIN_EMERGENCY_REASON_LENGTH karakter secara manual. Setelah terpenuhi, tunggu hitung mundur $EMERGENCY_COUNTDOWN_SECONDS detik untuk membuka jeda 5 menit."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(palette.textSecondary)
                setLineSpacing(dp(3).toFloat(), 1f)
            }
            addView(description, matchParentWidthParams(bottomMarginDp = 16))

            val warningView = TextView(appContext).apply {
                text = "Fitur tempel (paste) dinonaktifkan. Ketik alasan Anda secara manual."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(palette.warningText)
                visibility = View.GONE
            }
            pasteWarningText = warningView

            val inputField = NoPasteEditText(
                context = appContext,
                onPasteAttemptBlocked = {
                    warningView.visibility = View.VISIBLE
                },
            ).apply {
                hint = "Contoh: Perlu segera menghubungi keluarga karena keadaan darurat..."
                setHintTextColor(palette.textMuted)
                setTextColor(palette.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                gravity = Gravity.TOP or Gravity.START
                minLines = 3
                maxLines = 5
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = roundedBackground(
                    fillColor = palette.inputSurface,
                    radiusPx = dp(14).toFloat(),
                    strokeColor = palette.cardBorder,
                    strokeWidthPx = dp(1),
                )
            }
            reasonInput = inputField
            addView(inputField, matchParentWidthParams(bottomMarginDp = 8))
            addView(warningView, matchParentWidthParams(bottomMarginDp = 8))

            val counterView = TextView(appContext).apply {
                text = formatCharCounter(0)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(palette.textSecondary)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            charCounterText = counterView
            addView(counterView, matchParentWidthParams(bottomMarginDp = 18))

            val unlockButton = Button(appContext).apply {
                text = "Buka Akses (5 Menit)"
                isAllCaps = false
                isEnabled = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                minHeight = dp(52)
                minimumHeight = dp(52)
                stateListAnimator = null
                setOnClickListener {
                    val reason = reasonInput?.text?.toString().orEmpty().trim()
                    if (reason.length >= MIN_EMERGENCY_REASON_LENGTH &&
                        emergencyCountdownRemainingSeconds == 0
                    ) {
                        val callback = onEmergencyGrantedCallback
                        hideOverlay(force = true)
                        callback?.invoke(reason)
                    }
                }
            }
            unlockEmergencyButton = unlockButton
            applyEmergencyButtonStyle(unlockButton, enabled = false, palette = palette)
            addView(unlockButton, matchParentWidthParams(bottomMarginDp = 10))

            val cancelButton = Button(appContext).apply {
                text = "Kembali"
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(palette.textSecondary)
                minHeight = dp(48)
                minimumHeight = dp(48)
                background = roundedBackground(Color.TRANSPARENT, dp(14).toFloat())
                stateListAnimator = null
                setOnClickListener {
                    closeEmergencyPanel()
                }
            }
            addView(cancelButton, matchParentWidthParams(bottomMarginDp = 0))

            inputField.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val trimmedLen = s?.toString()?.trim()?.length ?: 0
                    handleEmergencyReasonChanged(trimmedLen, palette)
                }
            })
        }
    }

    private fun openEmergencyPanel(palette: OverlayPalette) {
        isEmergencyPanelVisible = true
        emergencyCountdownJob?.cancel()
        emergencyCountdownJob = null
        emergencyCountdownRemainingSeconds = EMERGENCY_COUNTDOWN_SECONDS

        reasonInput?.setText("")
        pasteWarningText?.visibility = View.GONE
        charCounterText?.text = formatCharCounter(0)
        charCounterText?.setTextColor(palette.textSecondary)
        unlockEmergencyButton?.let { button ->
            button.text = "Buka Akses (5 Menit)"
            applyEmergencyButtonStyle(button, enabled = false, palette = palette)
        }

        mainPanelContainer?.visibility = View.GONE
        emergencyPanelContainer?.visibility = View.VISIBLE

        reasonInput?.requestFocus()
        showKeyboard(reasonInput)
    }

    private fun closeEmergencyPanel() {
        isEmergencyPanelVisible = false
        emergencyCountdownJob?.cancel()
        emergencyCountdownJob = null
        emergencyCountdownRemainingSeconds = EMERGENCY_COUNTDOWN_SECONDS
        hideKeyboard()

        emergencyPanelContainer?.visibility = View.GONE
        mainPanelContainer?.visibility = View.VISIBLE
        rootView?.let {
            applyImmersiveSystemBars(it)
            it.requestFocus()
        }
    }

    private fun handleBackNavigationBlocked() {
        if (isEmergencyPanelVisible) {
            closeEmergencyPanel()
        } else {
            // Pada Mode Kunci Total (termasuk simulasi), tombol/gesture Back tidak pernah menutup overlay.
            reapplyImmersiveAndFocus()
        }
    }

    private fun registerBackInvokedBlockerIfSupported(targetView: View) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val dispatcher = targetView.findOnBackInvokedDispatcher() ?: return
        val callback = OnBackInvokedCallback {
            handleBackNavigationBlocked()
        }
        try {
            dispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                callback,
            )
            backInvokedCallbackApi33 = callback
        } catch (_: Exception) {
            backInvokedCallbackApi33 = null
        }
    }

    private fun unregisterBackInvokedBlockerIfSupported(targetView: View) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val callback = backInvokedCallbackApi33 as? OnBackInvokedCallback ?: return
        try {
            targetView.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(callback)
        } catch (_: Exception) {
            // Abaikan jika dispatcher sudah tidak aktif.
        } finally {
            backInvokedCallbackApi33 = null
        }
    }

    private fun handleEmergencyReasonChanged(trimmedLength: Int, palette: OverlayPalette) {
        val counterView = charCounterText ?: return
        val unlockButton = unlockEmergencyButton ?: return

        counterView.text = formatCharCounter(trimmedLength)

        if (trimmedLength < MIN_EMERGENCY_REASON_LENGTH) {
            counterView.setTextColor(palette.textSecondary)
            emergencyCountdownJob?.cancel()
            emergencyCountdownJob = null
            emergencyCountdownRemainingSeconds = EMERGENCY_COUNTDOWN_SECONDS
            unlockButton.text = "Buka Akses (5 Menit)"
            applyEmergencyButtonStyle(unlockButton, enabled = false, palette = palette)
            return
        }

        counterView.setTextColor(palette.accentPrimary)

        if (emergencyCountdownRemainingSeconds == 0) {
            unlockButton.text = "Buka Akses (5 Menit)"
            applyEmergencyButtonStyle(unlockButton, enabled = true, palette = palette)
            return
        }

        if (emergencyCountdownJob?.isActive == true) {
            return
        }

        emergencyCountdownRemainingSeconds = EMERGENCY_COUNTDOWN_SECONDS
        unlockButton.text = "Tunggu ${emergencyCountdownRemainingSeconds} detik..."
        applyEmergencyButtonStyle(unlockButton, enabled = false, palette = palette)

        emergencyCountdownJob = overlayScope?.launch {
            while (isActive && emergencyCountdownRemainingSeconds > 0) {
                delay(1_000L)
                val currentLength = reasonInput?.text?.toString()?.trim()?.length ?: 0
                if (currentLength < MIN_EMERGENCY_REASON_LENGTH) {
                    emergencyCountdownRemainingSeconds = EMERGENCY_COUNTDOWN_SECONDS
                    unlockButton.text = "Buka Akses (5 Menit)"
                    applyEmergencyButtonStyle(unlockButton, enabled = false, palette = palette)
                    return@launch
                }
                emergencyCountdownRemainingSeconds--
                if (emergencyCountdownRemainingSeconds > 0) {
                    unlockButton.text = "Tunggu ${emergencyCountdownRemainingSeconds} detik..."
                } else {
                    unlockButton.text = "Buka Akses (5 Menit)"
                    applyEmergencyButtonStyle(unlockButton, enabled = true, palette = palette)
                }
            }
        }
    }

    private fun startBlockCountdown() {
        blockCountdownJob?.cancel()
        blockCountdownJob = overlayScope?.launch {
            while (isActive) {
                val remaining = blockEndEpochMillis - System.currentTimeMillis()
                if (remaining <= 0L) {
                    countdownValueText?.text = "00:00"
                    val expiredCallback = onBlockExpiredCallback
                    hideOverlay(force = true)
                    expiredCallback?.invoke()
                    break
                }
                updateMainCountdownDisplay()
                delay(1_000L)
            }
        }
    }

    private fun updateMainCountdownDisplay() {
        val remaining = (blockEndEpochMillis - System.currentTimeMillis()).coerceAtLeast(0L)
        countdownValueText?.text = formatRemainingDuration(remaining)
    }

    private fun buildReminderMessage(prayer: PrayerName): String =
        "Hentikan aktivitas sejenak. Mari tunaikan shalat ${prayer.displayName} dengan tenang dan khusyuk."

    private fun applyEmergencyButtonStyle(
        button: Button,
        enabled: Boolean,
        palette: OverlayPalette,
    ) {
        button.isEnabled = enabled
        if (enabled) {
            button.background = roundedBackground(palette.emergencyActive, dp(14).toFloat())
            button.setTextColor(palette.onEmergencyActive)
        } else {
            button.background = roundedBackground(palette.disabledSurface, dp(14).toFloat())
            button.setTextColor(palette.disabledText)
        }
    }

    private fun showKeyboard(target: View?) {
        target ?: return
        target.post {
            val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideKeyboard() {
        val token = reasonInput?.windowToken ?: rootView?.windowToken ?: return
        val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(token, 0)
    }

    private fun isSystemInDarkMode(): Boolean {
        val nightModeFlags = appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return nightModeFlags == Configuration.UI_MODE_NIGHT_YES
    }

    private fun roundedBackground(
        fillColor: Int,
        radiusPx: Float,
        strokeColor: Int? = null,
        strokeWidthPx: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fillColor)
        cornerRadius = radiusPx
        if (strokeColor != null && strokeWidthPx > 0) {
            setStroke(strokeWidthPx, strokeColor)
        }
    }

    private fun wrapContentParams(
        topMarginDp: Int = 0,
        bottomMarginDp: Int = 0,
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply {
        topMargin = dp(topMarginDp)
        bottomMargin = dp(bottomMarginDp)
    }

    private fun matchWidthParams(
        widthPx: Int,
        topMarginDp: Int = 0,
        bottomMarginDp: Int = 0,
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        widthPx,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply {
        topMargin = dp(topMarginDp)
        bottomMargin = dp(bottomMarginDp)
    }

    private fun matchParentWidthParams(
        bottomMarginDp: Int = 0,
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply {
        bottomMargin = dp(bottomMarginDp)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            appContext.resources.displayMetrics,
        ).toInt()

    private data class OverlayPalette(
        val background: Int,
        val cardSurface: Int,
        val cardBorder: Int,
        val inputSurface: Int,
        val badgeSurface: Int,
        val badgeText: Int,
        val accentPrimary: Int,
        val emergencyActive: Int,
        val onEmergencyActive: Int,
        val disabledSurface: Int,
        val disabledText: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val textMuted: Int,
        val warningText: Int,
    ) {
        companion object {
            val LIGHT = OverlayPalette(
                background = Color.parseColor("#F4F7F4"),
                cardSurface = Color.parseColor("#FFFFFF"),
                cardBorder = Color.parseColor("#D5E1DA"),
                inputSurface = Color.parseColor("#F8FAF8"),
                badgeSurface = Color.parseColor("#D8F1E5"),
                badgeText = Color.parseColor("#0A4F3A"),
                accentPrimary = Color.parseColor("#0A4F3A"),
                emergencyActive = Color.parseColor("#9A6B11"),
                onEmergencyActive = Color.parseColor("#FFFFFF"),
                disabledSurface = Color.parseColor("#E1E7E3"),
                disabledText = Color.parseColor("#7D8A83"),
                textPrimary = Color.parseColor("#141E1A"),
                textSecondary = Color.parseColor("#4C5D55"),
                textMuted = Color.parseColor("#6B7B73"),
                warningText = Color.parseColor("#B3261E"),
            )

            val DARK = OverlayPalette(
                background = Color.parseColor("#0C1511"),
                cardSurface = Color.parseColor("#14231D"),
                cardBorder = Color.parseColor("#243A31"),
                inputSurface = Color.parseColor("#0F1B16"),
                badgeSurface = Color.parseColor("#173B2E"),
                badgeText = Color.parseColor("#8AD8B9"),
                accentPrimary = Color.parseColor("#74CBA8"),
                emergencyActive = Color.parseColor("#E6B84C"),
                onEmergencyActive = Color.parseColor("#2E2000"),
                disabledSurface = Color.parseColor("#22322B"),
                disabledText = Color.parseColor("#6E8278"),
                textPrimary = Color.parseColor("#EDF3EF"),
                textSecondary = Color.parseColor("#A5B8AE"),
                textMuted = Color.parseColor("#8A9D93"),
                warningText = Color.parseColor("#F2B8B5"),
            )
        }
    }

    /**
     * EditText anti-curang: mematikan seluruh jalur paste/tempel
     * (menu konteks, long-press action mode, shortcut Ctrl+V, rich content clipboard,
     * serta input massal dari clipboard strip keyboard).
     */
    private class NoPasteEditText(
        context: Context,
        private val onPasteAttemptBlocked: () -> Unit,
    ) : EditText(context) {

        private val clipboardManager: ClipboardManager? =
            context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

        init {
            isLongClickable = false
            setTextIsSelectable(false)

            val blockActionMode = object : ActionMode.Callback {
                override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean = false
                override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?): Boolean = false
                override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?): Boolean = false
                override fun onDestroyActionMode(mode: ActionMode?) = Unit
            }
            customSelectionActionModeCallback = blockActionMode
            customInsertionActionModeCallback = blockActionMode

            ViewCompat.setOnReceiveContentListener(
                this,
                arrayOf("text/*", "image/*"),
            ) { _, payload ->
                if (payload.source == ContentInfoCompat.SOURCE_CLIPBOARD ||
                    payload.source == ContentInfoCompat.SOURCE_DRAG_AND_DROP
                ) {
                    onPasteAttemptBlocked()
                    null
                } else {
                    payload
                }
            }

            filters = arrayOf(
                InputFilter { source, start, end, dest, dstart, dend ->
                    filterAntiPaste(source, start, end, dest, dstart, dend)
                }
            )
        }

        override fun onTextContextMenuItem(id: Int): Boolean {
            if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
                onPasteAttemptBlocked()
                return false
            }
            return super.onTextContextMenuItem(id)
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val isCtrlV = event.keyCode == KeyEvent.KEYCODE_V && event.isCtrlPressed
                val isShiftInsert = event.keyCode == KeyEvent.KEYCODE_INSERT && event.isShiftPressed
                if (isCtrlV || isShiftInsert) {
                    onPasteAttemptBlocked()
                    return true
                }
            }
            return super.dispatchKeyEvent(event)
        }

        private fun filterAntiPaste(
            source: CharSequence?,
            start: Int,
            end: Int,
            dest: Spanned?,
            dstart: Int,
            dend: Int,
        ): CharSequence? {
            if (source == null) return null
            val incoming = source.subSequence(start, end).toString()
            val replacedLength = (dend - dstart).coerceAtLeast(0)
            val netAdded = incoming.length - replacedLength

            if (netAdded <= 1) return null

            val clipboardText = readPrimaryClipText()
            val matchesClipboard = !clipboardText.isNullOrEmpty() &&
                incoming.length >= 2 &&
                (incoming == clipboardText || clipboardText.contains(incoming))

            if (matchesClipboard || netAdded > MAX_SINGLE_KEYSTROKE_BURST) {
                onPasteAttemptBlocked()
                return dest?.subSequence(dstart, dend) ?: ""
            }
            return null
        }

        private fun readPrimaryClipText(): String? = try {
            val clip = clipboardManager?.primaryClip
            if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0)?.coerceToText(context)?.toString()
            } else {
                null
            }
        } catch (_: SecurityException) {
            null
        }
    }

    companion object {
        const val MIN_EMERGENCY_REASON_LENGTH = 40
        const val EMERGENCY_COUNTDOWN_SECONDS = 15
        const val HIDE_COOLDOWN_MILLIS = 1_000L
        private const val FOCUS_RECOVERY_DELAY_MILLIS = 180L
        private const val MAX_CONTENT_WIDTH_DP = 440
        private const val MAX_SINGLE_KEYSTROKE_BURST = 12

        /**
         * Flag ketat untuk Mode Kunci Total:
         * - Wajib: FLAG_LAYOUT_IN_SCREEN, FLAG_LAYOUT_NO_LIMITS, FLAG_KEEP_SCREEN_ON.
         * - DILARANG: FLAG_NOT_FOCUSABLE dan FLAG_NOT_TOUCH_MODAL (agar sentuhan & tombol Back tertahan di overlay).
         */
        @Suppress("DEPRECATION")
        fun buildFullScreenLockFlags(): Int =
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS or
                WindowManager.LayoutParams.FLAG_FULLSCREEN

        fun shouldInterceptKeyCode(keyCode: Int): Boolean =
            keyCode == KeyEvent.KEYCODE_BACK ||
                keyCode == KeyEvent.KEYCODE_ESCAPE ||
                keyCode == KeyEvent.KEYCODE_APP_SWITCH ||
                keyCode == KeyEvent.KEYCODE_MENU ||
                keyCode == KeyEvent.KEYCODE_HOME

        fun formatRemainingDuration(remainingMillis: Long): String {
            val totalSeconds = ((remainingMillis + 999L) / 1_000L).coerceAtLeast(0L)
            val hours = totalSeconds / 3600L
            val minutes = (totalSeconds % 3600L) / 60L
            val seconds = totalSeconds % 60L

            return if (hours > 0L) {
                String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(Locale.US, "%02d:%02d", minutes, seconds)
            }
        }

        fun formatCharCounter(currentLength: Int): String {
            val remaining = (MIN_EMERGENCY_REASON_LENGTH - currentLength).coerceAtLeast(0)
            return if (remaining > 0) {
                "$currentLength / $MIN_EMERGENCY_REASON_LENGTH karakter (kurang $remaining karakter lagi)"
            } else {
                "$currentLength / $MIN_EMERGENCY_REASON_LENGTH karakter terpenuhi"
            }
        }
    }
}
