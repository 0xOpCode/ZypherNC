package dev.zyphernc.module

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.libxposed.service.XposedService
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity(), App.ServiceStateListener {
    private object Palette {
        val bgMidnight = Color.parseColor("#100E20")
        val bgHeader = Color.parseColor("#17142E")
        val bgSurface = Color.parseColor("#1B1736")
        val bgSecondary = Color.parseColor("#241F45")
        val bgTabActive = Color.parseColor("#2A2352")
        val bgTrack = Color.parseColor("#2B2552")
        val borderPlum = Color.parseColor("#2F285C")
        val borderSoft = Color.parseColor("#3F3673")
        val divider = Color.parseColor("#27214A")
        val gold = Color.parseColor("#F5C563")
        val amberBg = Color.parseColor("#3B2E14")
        val amberBorder = Color.parseColor("#8A6B26")
        val crimsonBg = Color.parseColor("#3D1628")
        val crimsonBorder = Color.parseColor("#8F3250")
        val crimsonText = Color.parseColor("#FDA4AF")
        val emeraldBg = Color.parseColor("#143B34")
        val emeraldBorder = Color.parseColor("#2A7A68")
        val emeraldText = Color.parseColor("#6EE7B7")
        val textPrimary = Color.parseColor("#F3EFFF")
        val textSecondary = Color.parseColor("#B4ACDA")
        val inkDark = Color.parseColor("#121024")
        val rippleLight = Color.parseColor("#33FFFFFF")
        val rippleDark = Color.parseColor("#26121024")
    }

    private enum class Tab { OVERVIEW, LOGS }

    private lateinit var overviewTabBtn: TextView
    private lateinit var logsTabBtn: TextView
    private lateinit var overviewContainer: LinearLayout
    private lateinit var logsContainer: LinearLayout

    private lateinit var statusPill: TextView
    private lateinit var heroSummaryView: TextView
    private lateinit var frameworkValueView: TextView
    private lateinit var apiValueView: TextView
    private lateinit var scopeValueView: TextView
    private lateinit var updateStatusView: TextView
    private lateinit var downloadProgress: ProgressBar
    private lateinit var checkButton: Button
    private lateinit var installButton: Button

    private lateinit var logsListContainer: LinearLayout
    private lateinit var logsCountSummary: TextView
    private val filterViews = LinkedHashMap<String?, TextView>()

    private var activeTab = Tab.OVERVIEW
    private var activeLevelFilter: String? = null
    private var cachedLogs: List<LogStore.Entry> = emptyList()

    private var mascotFloatAnimator: ObjectAnimator? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var pendingRelease: AppUpdater.ReleaseAsset? = null
    private var downloadedApk: File? = null

    private val logListener: () -> Unit = {
        runOnUiThread { refreshLogs() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.bgMidnight)
        }

        val header = buildTopHeader()
        val tabBar = buildTabBar()
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }

        overviewContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(buildHeroCard())
            addView(buildFrameworkCard(), marginTop(14))
            addView(buildUpdaterCard(), marginTop(14))
        }

        logsContainer = buildLogsTab().apply {
            visibility = View.GONE
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(28))
            addView(overviewContainer)
            addView(logsContainer)
        }

        scroll.addView(body)
        root.addView(header)
        root.addView(tabBar)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            header.setPadding(dp(18), bars.top + dp(12), dp(18), dp(14))
            body.setPadding(dp(18), dp(14), dp(18), bars.bottom + dp(28))
            insets
        }

        setContentView(root)
        updateTabVisuals()
        refreshLogs()
        runUpdateCheck()
    }

    private fun buildTopHeader(): LinearLayout {
        val headerBg = LayerDrawable(
            arrayOf(
                GradientDrawable().apply { setColor(Palette.bgHeader) },
                GradientDrawable().apply { setColor(Palette.borderPlum) }
            )
        ).apply {
            setLayerInset(1, 0, 0, 0, 0)
            setLayerGravity(1, Gravity.BOTTOM)
            setLayerHeight(1, dp(1))
        }

        val miniAvatar = createRoundedMascot(sizeDp = 38, borderDp = 1.5f)

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = "ZypherNC"
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Palette.textPrimary)
            })
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_sparkle)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                    marginStart = dp(6)
                }
            })
        }

        val subtitleView = TextView(this).apply {
            text = "Mystic Hook Workshop"
            textSize = 12f
            setTextColor(Palette.textSecondary)
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
                marginEnd = dp(8)
            }
            addView(titleRow)
            addView(subtitleView)
        }

        val versionPill = TextView(this).apply {
            text = "v${BuildConfig.VERSION_NAME}"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.gold)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = pillDrawable(Palette.bgSecondary, Palette.borderSoft, 999)
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = headerBg
            elevation = dp(4).toFloat()
            addView(miniAvatar)
            addView(titleCol)
            addView(versionPill)
        }
    }

    private fun buildTabBar(): LinearLayout {
        overviewTabBtn = TextView(this).apply {
            text = "Overview"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { switchTab(Tab.OVERVIEW) }
        }

        logsTabBtn = TextView(this).apply {
            text = "Logs (0)"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { switchTab(Tab.LOGS) }
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = pillDrawable(Palette.bgHeader, Palette.borderPlum, 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(18), dp(14), dp(18), 0)
            }
            addView(overviewTabBtn)
            addView(logsTabBtn)
        }
    }

    private fun switchTab(tab: Tab) {
        if (activeTab == tab) return
        activeTab = tab
        updateTabVisuals()
        if (tab == Tab.LOGS) refreshLogs()
    }

    private fun updateTabVisuals() {
        val isOverview = activeTab == Tab.OVERVIEW
        overviewContainer.visibility = if (isOverview) View.VISIBLE else View.GONE
        logsContainer.visibility = if (isOverview) View.GONE else View.VISIBLE

        if (isOverview) {
            overviewTabBtn.setTextColor(Palette.gold)
            overviewTabBtn.background = pillDrawable(Palette.bgTabActive, Palette.borderSoft, 10)
            logsTabBtn.setTextColor(Palette.textSecondary)
            logsTabBtn.background = null
        } else {
            logsTabBtn.setTextColor(Palette.gold)
            logsTabBtn.background = pillDrawable(Palette.bgTabActive, Palette.borderSoft, 10)
            overviewTabBtn.setTextColor(Palette.textSecondary)
            overviewTabBtn.background = null
        }
    }

    private fun buildHeroCard(): LinearLayout {
        val mascot = createRoundedMascot(sizeDp = 76, borderDp = 2f)
        mascotFloatAnimator = ObjectAnimator.ofFloat(mascot, View.TRANSLATION_Y, -dp(2).toFloat(), dp(3).toFloat()).apply {
            duration = 2200L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }

        statusPill = TextView(this).apply {
            text = "Checking..."
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(4), dp(12), dp(4))
            applyInactivePillStyle()
        }

        val headline = TextView(this).apply {
            text = "Module Companion"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.textPrimary)
            setPadding(0, dp(8), 0, dp(4))
        }

        heroSummaryView = TextView(this).apply {
            text = "Waiting for Vector binder..."
            textSize = 13f
            setTextColor(Palette.textSecondary)
            setLineSpacing(dp(2).toFloat(), 1f)
        }

        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(16)
            }
            addView(statusPill, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(headline)
            addView(heroSummaryView)
        }

        return cardContainer().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(mascot)
            addView(rightCol)
        }
    }

    private fun buildFrameworkCard(): LinearLayout {
        val heading = sectionHeading("Framework & Hook")
        frameworkValueView = TextView(this)
        apiValueView = TextView(this)
        scopeValueView = TextView(this)
        val hookValueView = TextView(this)

        return cardContainer().apply {
            addView(heading)
            addView(infoRow("Framework", frameworkValueView, "Not bound"))
            addView(rowDivider())
            addView(infoRow("API Level", apiValueView, "--"))
            addView(rowDivider())
            addView(infoRow("Target Scope", scopeValueView, "None selected"))
            addView(rowDivider())
            addView(infoRow("Active Hook", hookValueView, "verifyPayload, verifyApk/Dex/Lib, manualMode"))
        }
    }

    private fun buildUpdaterCard(): LinearLayout {
        val heading = sectionHeading("Release Updates")

        updateStatusView = TextView(this).apply {
            text = "Checking GitHub releases..."
            textSize = 14f
            setTextColor(Palette.textSecondary)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(4), 0, dp(12))
        }

        downloadProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            progressDrawable = buildProgressDrawable()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(6)
            ).apply {
                bottomMargin = dp(14)
            }
        }

        checkButton = styledButton(
            label = "Check for Updates",
            fillColor = Palette.bgSecondary,
            strokeColor = Palette.borderSoft,
            textColor = Palette.textPrimary,
            rippleColor = Palette.rippleLight,
            iconRes = R.drawable.ic_refresh
        ).apply {
            setOnClickListener { runUpdateCheck() }
        }

        installButton = styledButton(
            label = "Download & Install Update",
            fillColor = Palette.gold,
            strokeColor = Palette.gold,
            textColor = Palette.inkDark,
            rippleColor = Palette.rippleDark,
            iconRes = R.drawable.ic_download
        ).apply {
            visibility = View.GONE
            setOnClickListener { handleInstallClick() }
        }

        return cardContainer().apply {
            addView(heading)
            addView(updateStatusView)
            addView(downloadProgress)
            addView(checkButton)
            addView(installButton, marginTop(10))
        }
    }

    private fun buildLogsTab(): LinearLayout {
        logsCountSummary = TextView(this).apply {
            text = "Cached Logs"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.gold)
        }

        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(12))
        }

        val filters = listOf(
            null to "All",
            "I" to "Info",
            "W" to "Warn",
            "E" to "Error"
        )
        for ((index, pair) in filters.withIndex()) {
            val (level, label) = pair
            val chip = TextView(this).apply {
                text = label
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(14), dp(7), dp(14), dp(7))
                setOnClickListener {
                    activeLevelFilter = level
                    updateFilterVisuals()
                    renderLogEntries()
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (index > 0) marginStart = dp(8)
            }
            filterViews[level] = chip
            filterRow.addView(chip, lp)
        }
        updateFilterVisuals()

        val refreshBtn = compactActionButton("Refresh", R.drawable.ic_refresh, Palette.textPrimary) {
            refreshLogs()
        }
        val copyBtn = compactActionButton("Copy", R.drawable.ic_copy, Palette.textPrimary) {
            copyVisibleLogs()
        }
        val clearBtn = compactActionButton("Clear", R.drawable.ic_trash, Palette.crimsonText) {
            LogStore.clear(this)
            Toast.makeText(this, "Cached logs cleared", Toast.LENGTH_SHORT).show()
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val gap = dp(8)
            addView(refreshBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap })
            addView(copyBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap })
            addView(clearBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        val controlsCard = cardContainer().apply {
            addView(logsCountSummary)
            addView(filterRow)
            addView(actionRow)
        }

        logsListContainer = cardContainer().apply {
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(controlsCard)
            addView(logsListContainer, marginTop(14))
        }
    }

    private fun updateFilterVisuals() {
        for ((level, chip) in filterViews) {
            val selected = level == activeLevelFilter
            if (!selected) {
                chip.setTextColor(Palette.textSecondary)
                chip.background = pillDrawable(Palette.bgSecondary, Palette.borderPlum, 999)
                continue
            }
            when (level) {
                "I" -> {
                    chip.setTextColor(Palette.emeraldText)
                    chip.background = pillDrawable(Palette.emeraldBg, Palette.emeraldBorder, 999)
                }
                "W" -> {
                    chip.setTextColor(Palette.gold)
                    chip.background = pillDrawable(Palette.amberBg, Palette.amberBorder, 999)
                }
                "E" -> {
                    chip.setTextColor(Palette.crimsonText)
                    chip.background = pillDrawable(Palette.crimsonBg, Palette.crimsonBorder, 999)
                }
                else -> {
                    chip.setTextColor(Palette.inkDark)
                    chip.background = pillDrawable(Palette.gold, Palette.gold, 999)
                }
            }
        }
    }

    private fun compactActionButton(
        label: String,
        iconRes: Int,
        textColor: Int,
        onClick: () -> Unit
    ): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(textColor)
        minHeight = dp(40)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        val icon = ContextCompat.getDrawable(this@MainActivity, iconRes)
        icon?.setBounds(0, 0, dp(16), dp(16))
        setCompoundDrawables(icon, null, null, null)
        compoundDrawablePadding = dp(6)
        gravity = Gravity.CENTER
        val content = pillDrawable(Palette.bgSecondary, Palette.borderSoft, 12)
        background = RippleDrawable(ColorStateList.valueOf(Palette.rippleLight), content, content)
        setOnClickListener { onClick() }
    }

    private fun refreshLogs() {
        cachedLogs = LogStore.readAll(this)
        logsTabBtn.text = "Logs (${cachedLogs.size})"
        renderLogEntries()
    }

    private fun filteredLogs(): List<LogStore.Entry> =
        if (activeLevelFilter == null) cachedLogs else cachedLogs.filter { it.level == activeLevelFilter }

    private fun renderLogEntries() {
        val visible = filteredLogs().take(150)
        logsCountSummary.text = "Cached Logs (${visible.size} of ${cachedLogs.size})"
        logsListContainer.removeAllViews()

        if (visible.isEmpty()) {
            val emptyBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(28), dp(16), dp(28))
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_sparkle)
                    layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                })
                addView(TextView(this@MainActivity).apply {
                    text = if (cachedLogs.isEmpty()) "No hook logs cached yet" else "No logs match this filter"
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Palette.textPrimary)
                    setPadding(0, dp(10), 0, dp(4))
                })
                addView(TextView(this@MainActivity).apply {
                    text = "Open a scoped app in Vector to stream hook logs into app cache."
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    setTextColor(Palette.textSecondary)
                })
            }
            logsListContainer.addView(emptyBox)
            return
        }

        visible.forEachIndexed { index, entry ->
            if (index > 0) logsListContainer.addView(rowDivider())
            logsListContainer.addView(buildLogRow(entry))
        }
    }

    private fun buildLogRow(entry: LogStore.Entry): LinearLayout {
        val (badgeLabel, badgeText, badgeFill, badgeStroke) = when (entry.level) {
            "E" -> Quad("ERR", Palette.crimsonText, Palette.crimsonBg, Palette.crimsonBorder)
            "W" -> Quad("WARN", Palette.gold, Palette.amberBg, Palette.amberBorder)
            else -> Quad("INFO", Palette.emeraldText, Palette.emeraldBg, Palette.emeraldBorder)
        }

        val levelChip = TextView(this).apply {
            text = badgeLabel
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(badgeText)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = pillDrawable(badgeFill, badgeStroke, 6)
        }

        val timeView = TextView(this).apply {
            text = timeFormat.format(Date(entry.timestamp))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Palette.textSecondary)
            setPadding(dp(8), 0, dp(8), 0)
        }

        val procView = TextView(this).apply {
            text = entry.process
            textSize = 11f
            setTextColor(Palette.textSecondary)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(levelChip)
            addView(timeView)
            addView(procView)
        }

        val messageView = TextView(this).apply {
            text = entry.message
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Palette.textPrimary)
            setTextIsSelectable(true)
            setPadding(0, dp(6), 0, 0)
            setLineSpacing(dp(2).toFloat(), 1f)
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(12), dp(4), dp(12))
            addView(metaRow)
            addView(messageView)
        }
    }

    private data class Quad(val a: String, val b: Int, val c: Int, val d: Int)

    private fun copyVisibleLogs() {
        val visible = filteredLogs()
        if (visible.isEmpty()) {
            Toast.makeText(this, "No logs to copy", Toast.LENGTH_SHORT).show()
            return
        }
        val text = visible.joinToString("\n") { e ->
            "[${timeFormat.format(Date(e.timestamp))}] [${e.level}] [${e.process}] ${e.message}"
        }
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("ZypherNC Logs", text))
        Toast.makeText(this, "Copied ${visible.size} log entries", Toast.LENGTH_SHORT).show()
    }

    private fun createRoundedMascot(sizeDp: Int, borderDp: Float): ImageView {
        val px = dp(sizeDp)
        return ImageView(this).apply {
            setImageResource(R.drawable.mascot_avatar)
            scaleType = ImageView.ScaleType.CENTER_CROP
            val pad = dp(borderDp.toInt().coerceAtLeast(1))
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Palette.bgHeader)
                setStroke(dp(borderDp.toInt().coerceAtLeast(1)), Palette.gold)
            }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(px, px)
        }
    }

    private fun cardContainer(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(18), dp(18), dp(18))
        background = pillDrawable(Palette.bgSurface, Palette.borderPlum, 20)
    }

    private fun sectionHeading(title: String): TextView = TextView(this).apply {
        text = title
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Palette.gold)
        setPadding(0, 0, 0, dp(10))
    }

    private fun infoRow(label: String, valueView: TextView, initialValue: String): LinearLayout {
        val labelView = TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(Palette.textSecondary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.42f)
        }
        valueView.apply {
            text = initialValue
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.textPrimary)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.58f)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            addView(labelView)
            addView(valueView)
        }
    }

    private fun rowDivider(): View = View(this).apply {
        setBackgroundColor(Palette.divider)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun styledButton(
        label: String,
        fillColor: Int,
        strokeColor: Int,
        textColor: Int,
        rippleColor: Int,
        iconRes: Int
    ): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(textColor)
        minHeight = dp(48)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        val icon = ContextCompat.getDrawable(this@MainActivity, iconRes)
        icon?.setBounds(0, 0, dp(18), dp(18))
        setCompoundDrawables(icon, null, null, null)
        compoundDrawablePadding = dp(8)
        gravity = Gravity.CENTER
        val content = pillDrawable(fillColor, strokeColor, 14)
        background = RippleDrawable(ColorStateList.valueOf(rippleColor), content, content)
    }

    private fun buildProgressDrawable(): LayerDrawable {
        val track = GradientDrawable().apply {
            cornerRadius = dp(999).toFloat()
            setColor(Palette.bgTrack)
        }
        val fill = ClipDrawable(
            GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(Palette.gold)
            },
            Gravity.START,
            ClipDrawable.HORIZONTAL
        )
        return LayerDrawable(arrayOf(track, fill)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
    }

    private fun pillDrawable(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun TextView.applyActivePillStyle() {
        setTextColor(Palette.emeraldText)
        background = pillDrawable(Palette.emeraldBg, Palette.emeraldBorder, 999)
    }

    private fun TextView.applyInactivePillStyle() {
        setTextColor(Palette.crimsonText)
        background = pillDrawable(Palette.crimsonBg, Palette.crimsonBorder, 999)
    }

    private fun marginTop(dpValue: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(dpValue)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onStart() {
        super.onStart()
        App.addServiceListener(this)
        LogStore.addListener(logListener)
    }

    override fun onResume() {
        super.onResume()
        refreshLogs()
        val apk = downloadedApk
        if (apk != null && apk.exists() && AppUpdater.canInstallPackages(this)) {
            downloadedApk = null
            AppUpdater.launchApkInstaller(this, apk)
        }
    }

    override fun onStop() {
        LogStore.removeListener(logListener)
        App.removeServiceListener(this)
        super.onStop()
    }

    override fun onDestroy() {
        mascotFloatAnimator?.cancel()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onServiceStateChanged(service: XposedService?) {
        runOnUiThread {
            if (service == null) {
                statusPill.text = "Inactive"
                statusPill.applyInactivePillStyle()
                heroSummaryView.text = "Enable ZypherNC inside Vector Manager, then select a test app."
                frameworkValueView.text = "Not bound"
                apiValueView.text = "--"
                scopeValueView.text = "None selected"
            } else {
                statusPill.text = "Active"
                statusPill.applyActivePillStyle()
                heroSummaryView.text = "Connected to ${service.frameworkName}. Open a scoped app to trigger hooks."
                frameworkValueView.text = "${service.frameworkName} ${service.frameworkVersion} (${service.frameworkVersionCode})"
                apiValueView.text = "libxposed ${service.apiVersion}"
                scopeValueView.text = if (service.scope.isEmpty()) {
                    "None selected"
                } else {
                    service.scope.joinToString("\n")
                }
            }
        }
    }

    private fun runUpdateCheck() {
        checkButton.isEnabled = false
        downloadProgress.visibility = View.GONE
        updateStatusView.text = "Checking GitHub releases..."
        ioExecutor.execute {
            val result = AppUpdater.checkLatestRelease()
            runOnUiThread {
                checkButton.isEnabled = true
                when (result) {
                    is AppUpdater.CheckResult.UpdateAvailable -> {
                        pendingRelease = result.release
                        updateStatusView.text =
                            "New release ready: v${result.release.versionName} (${result.release.assetName})"
                        installButton.visibility = View.VISIBLE
                        installButton.isEnabled = true
                        installButton.text = "Download & Install v${result.release.versionName}"
                    }
                    is AppUpdater.CheckResult.UpToDate -> {
                        pendingRelease = null
                        installButton.visibility = View.GONE
                        updateStatusView.text = "Installed build v${result.currentVersion} matches latest release."
                    }
                    is AppUpdater.CheckResult.Error -> {
                        updateStatusView.text = "Update check failed: ${result.message}"
                    }
                }
            }
        }
    }

    private fun handleInstallClick() {
        val release = pendingRelease ?: return
        checkButton.isEnabled = false
        installButton.isEnabled = false
        downloadProgress.progress = 0
        downloadProgress.visibility = View.VISIBLE
        updateStatusView.text = "Downloading ${release.assetName}..."

        ioExecutor.execute {
            val downloadResult = AppUpdater.downloadApk(this, release.downloadUrl) { pct ->
                runOnUiThread {
                    downloadProgress.progress = pct
                    updateStatusView.text = "Downloading ${release.assetName}: $pct%"
                }
            }
            runOnUiThread {
                checkButton.isEnabled = true
                installButton.isEnabled = true
                downloadResult.onSuccess { apkFile ->
                    downloadProgress.progress = 100
                    if (AppUpdater.canInstallPackages(this)) {
                        updateStatusView.text = "Launching installer for v${release.versionName}"
                        AppUpdater.launchApkInstaller(this, apkFile)
                    } else {
                        downloadedApk = apkFile
                        updateStatusView.text =
                            "Allow app installs for ZypherNC, then return to finish updating."
                        AppUpdater.openInstallPermissionSettings(this)
                    }
                }.onFailure { err ->
                    downloadProgress.visibility = View.GONE
                    updateStatusView.text = "Download failed: ${err.message}"
                }
            }
        }
    }
}
