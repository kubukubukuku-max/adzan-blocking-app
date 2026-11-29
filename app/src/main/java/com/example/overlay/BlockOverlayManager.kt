package com.example.overlay

import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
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
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ContentInfoCompat
import androidx.core.view.ViewCompat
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

    private var prayerTitleText: TextView? = null
    private var countdownValueText: TextView? = null
    private var reasonInput: NoPasteEditText? = null
    private var pasteWarningText: TextView? = null
    private var charCounterText: TextView? = null
    private var unlockEmergencyButton: Button? = null

    private var activePrayer: PrayerName? = null
    private var blockEndEpochMillis: Long = 0L
    private var isEmergencyPanelVisible: Boolean = false
    private var emergencyCountdownRemainingSeconds: Int = EMERGENCY_COUNTDOWN_SECONDS
    private var lastAppliedDarkMode: Boolean? = null

    private var onCloseAppCallback: (() -> Unit)? = null
    private var onEmergencyGrantedCallback: ((String) -> Unit)? = null
    private var onBlockExpiredCallback: (() -> Unit)? = null

    val isShowing: Boolean
        get() = rootView != null

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    fun show(
        prayer: PrayerName,
        blockEndEpochMillis: Long,
        onCloseApp: () -> Unit,
        onEmergencyGranted: (reason: String) -> Unit,
        onBlockExpired: () -> Unit,
    ) {
        if (!canDrawOverlays()) return

        this.activePrayer = prayer
        this.blockEndEpochMillis = blockEndEpochMillis
        this.onCloseAppCallback = onCloseApp
        this.onEmergencyGrantedCallback = onEmergencyGranted
        this.onBlockExpiredCallback = onBlockExpired

        val isDark = isSystemInDarkMode()
        if (rootView != null && lastAppliedDarkMode == isDark) {
            prayerTitleText?.text = "Waktu ${prayer.displayName}"
            updateMainCountdownDisplay()
            return
        }

        if (rootView != null) {
            hide()
        }

        lastAppliedDarkMode = isDark
        isEmergencyPanelVisible = false
        emergencyCountdownRemainingSeconds = EMERGENCY_COUNTDOWN_SECONDS
        overlayScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        val palette = if (isDark) OverlayPalette.DARK else OverlayPalette.LIGHT
        val createdRoot = buildOverlayView(prayer, palette)
        rootView = createdRoot

        val params = createWindowLayoutParams()
        try {
            windowManager.addView(createdRoot, params)
            startBlockCountdown()
        } catch (_: WindowManager.BadTokenException) {
            cleanupState()
        } catch (_: SecurityException) {
            cleanupState()
        } catch (_: IllegalStateException) {
            cleanupState()
        }
    }

    fun hide() {
        hideKeyboard()
        val viewToRemove = rootView
        if (viewToRemove != null) {
            try {
                windowManager.removeViewImmediate(viewToRemove)
            } catch (_: IllegalArgumentException) {
                // View sudah terlepas dari WindowManager.
            } catch (_: IllegalStateException) {
                // Window sudah tidak aktif.
            }
        }
        cleanupState()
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
        prayerTitleText = null
        countdownValueText = null
        reasonInput = null
        pasteWarningText = null
        charCounterText = null
        unlockEmergencyButton = null
        isEmergencyPanelVisible = false
        emergencyCountdownRemainingSeconds = EMERGENCY_COUNTDOWN_SECONDS
        lastAppliedDarkMode = null
    }

    private fun createWindowLayoutParams(): WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun buildOverlayView(
        prayer: PrayerName,
        palette: OverlayPalette,
    ): FrameLayout {
        val container = object : FrameLayout(appContext) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    if (isEmergencyPanelVisible) {
                        closeEmergencyPanel()
                    } else {
                        onCloseAppCallback?.invoke()
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(palette.background)
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
        }

        val scrollView = ScrollView(appContext).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        val centerHost = FrameLayout(appContext).apply {
            setPadding(dp(24), dp(48), dp(24), dp(36))
        }

        val mainPanel = buildMainBlockerPanel(prayer, palette)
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
    ): LinearLayout {
        val maxContentWidthPx = minOf(
            appContext.resources.displayMetrics.widthPixels - dp(48),
            dp(MAX_CONTENT_WIDTH_DP),
        )

        return LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(maxContentWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)

            // Badge tenang ShalatGuard
            val badgeText = TextView(appContext).apply {
                text = "SHALATGUARD • FOKUS IBADAH"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(palette.badgeText)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                letterSpacing = 0.08f
                setPadding(dp(14), dp(7), dp(14), dp(7))
                background = roundedBackground(palette.badgeSurface, dp(20).toFloat())
            }
            addView(badgeText, wrapContentParams(bottomMarginDp = 24))

            // Nama waktu shalat
            val titleView = TextView(appContext).apply {
                text = "Waktu ${prayer.displayName}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
                setTextColor(palette.textPrimary)
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                gravity = Gravity.CENTER
            }
            prayerTitleText = titleView
            addView(titleView, wrapContentParams(bottomMarginDp = 10))

            // Pesan pengingat singkat & tenang
            val subtitleView = TextView(appContext).apply {
                text = "Aplikasi di luar Whitelist dijeda sementara agar waktu shalat lebih tenang dan khusyuk."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(palette.textSecondary)
                gravity = Gravity.CENTER
                setLineSpacing(dp(4).toFloat(), 1f)
            }
            addView(subtitleView, matchWidthParams(maxContentWidthPx, bottomMarginDp = 28))

            // Kartu hitung mundur sisa blokir real-time
            val timerCard = LinearLayout(appContext).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(24), dp(22), dp(24), dp(22))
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
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
                    setTextColor(palette.accentPrimary)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    fontFeatureSettings = "tnum"
                }
                countdownValueText = timerValue
                addView(timerValue, wrapContentParams(bottomMarginDp = 4))

                val timerHint = TextView(appContext).apply {
                    text = "Otomatis terbuka kembali setelah durasi selesai"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(palette.textSecondary)
                    gravity = Gravity.CENTER
                }
                addView(timerHint, wrapContentParams(topMarginDp = 4))
            }
            addView(timerCard, matchWidthParams(maxContentWidthPx, bottomMarginDp = 28))

            // Tombol utama: Tutup Aplikasi (kembali ke Home)
            val closeButton = Button(appContext).apply {
                text = "Tutup Aplikasi"
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(palette.onAccentPrimary)
                minHeight = dp(54)
                minimumHeight = dp(54)
                background = roundedBackground(palette.accentPrimary, dp(16).toFloat())
                stateListAnimator = null
                setOnClickListener {
                    onCloseAppCallback?.invoke()
                }
            }
            addView(closeButton, matchWidthParams(maxContentWidthPx, bottomMarginDp = 18))

            // Tombol teks kecil di bagian bawah: Akses Darurat
            val emergencyLink = TextView(appContext).apply {
                text = "Akses Darurat"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(palette.textMuted)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                minHeight = dp(48)
                minWidth = dp(120)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setOnClickListener {
                    openEmergencyPanel(palette)
                }
            }
            addView(emergencyLink, wrapContentParams(topMarginDp = 4))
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
            layoutParams = LinearLayout.LayoutParams(maxContentWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)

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
                        hide()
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
                    hide()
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
        bottomMarginDp: Int = 0,
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        widthPx,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply {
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
        val onAccentPrimary: Int,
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
                onAccentPrimary = Color.parseColor("#FFFFFF"),
                emergencyActive = Color.parseColor("#9A6B11"),
                onEmergencyActive = Color.parseColor("#FFFFFF"),
                disabledSurface = Color.parseColor("#E1E7E3"),
                disabledText = Color.parseColor("#7D8A83"),
                textPrimary = Color.parseColor("#141E1A"),
                textSecondary = Color.parseColor("#4C5D55"),
                textMuted = Color.parseColor("#718078"),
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
                onAccentPrimary = Color.parseColor("#03291C"),
                emergencyActive = Color.parseColor("#E6B84C"),
                onEmergencyActive = Color.parseColor("#2E2000"),
                disabledSurface = Color.parseColor("#22322B"),
                disabledText = Color.parseColor("#6E8278"),
                textPrimary = Color.parseColor("#EDF3EF"),
                textSecondary = Color.parseColor("#A5B8AE"),
                textMuted = Color.parseColor("#7D9187"),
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
        private const val MAX_CONTENT_WIDTH_DP = 440
        private const val MAX_SINGLE_KEYSTROKE_BURST = 12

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
