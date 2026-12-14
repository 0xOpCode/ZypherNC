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
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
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
        val textHint = Color.parseColor("#7E76A8")
        val inkDark = Color.parseColor("#121024")
        val rippleLight = Color.parseColor("#33FFFFFF")
        val rippleDark = Color.parseColor("#26121024")
    }

    private enum class Tab { OVERVIEW, RULES, LOGS }

    private lateinit var overviewTabBtn: TextView
    private lateinit var rulesTabBtn: TextView
    private lateinit var logsTabBtn: TextView
    private lateinit var overviewContainer: LinearLayout
    private lateinit var rulesContainer: LinearLayout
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

    private lateinit var ruleFormHeading: TextView
    private lateinit var ruleSyncHintView: TextView
    private lateinit var urlPatternInput: EditText
    private lateinit var statusCodeInput: EditText
    private lateinit var contentTypeInput: EditText
    private lateinit var responseBodyInput: EditText
    private lateinit var saveRuleButton: Button
    private lateinit var cancelRuleEditButton: Button
    private lateinit var rulesListHeading: TextView
    private lateinit var rulesListContainer: LinearLayout

    private lateinit var logsListContainer: LinearLayout
    private lateinit var logsCountSummary: TextView
    private lateinit var loggingToggleChip: TextView
    private lateinit var checklistDropdownBtn: TextView
    private lateinit var checklistPanel: LinearLayout
    private lateinit var logSearchInput: EditText
    private val filterViews = LinkedHashMap<String?, TextView>()
    private val categoryFilterViews = LinkedHashMap<String?, TextView>()
    private val checklistIndicators = LinkedHashMap<String, TextView>()

    private var activeTab = Tab.OVERVIEW
    private var activeLevelFilter: String? = null
    private var activeCategoryFilter: String? = null
    private var logSearchQuery: String = ""
    private var checklistExpanded = false
    private var currentLogConfig = MockRuleStore.LogConfig()
    private var cachedLogs: List<LogStore.Entry> = emptyList()
    private var currentRules: List<MockRuleStore.Rule> = emptyList()
    private var editingRuleId: String? = null
    private var boundService: XposedService? = null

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

        rulesContainer = buildRulesTab().apply {
            visibility = View.GONE
        }

        logsContainer = buildLogsTab().apply {
            visibility = View.GONE
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(28))
            addView(overviewContainer)
            addView(rulesContainer)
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
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.ime() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            header.setPadding(dp(18), bars.top + dp(12), dp(18), dp(14))
            body.setPadding(dp(18), dp(14), dp(18), bars.bottom + dp(28))
            insets
        }

        setContentView(root)
        updateTabVisuals()
        refreshRules()
        refreshLogConfig()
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
        overviewTabBtn = tabButton("Overview") { switchTab(Tab.OVERVIEW) }
        rulesTabBtn = tabButton("Rules (0)") { switchTab(Tab.RULES) }
        logsTabBtn = tabButton("Logs (0)") { switchTab(Tab.LOGS) }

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
            addView(rulesTabBtn)
            addView(logsTabBtn)
        }
    }

    private fun tabButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12.5f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(10), dp(8), dp(10))
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        setOnClickListener { onClick() }
    }

    private fun switchTab(tab: Tab) {
        if (activeTab == tab) return
        activeTab = tab
        updateTabVisuals()
        if (tab == Tab.RULES) refreshRules()
        if (tab == Tab.LOGS) refreshLogs()
    }

    private fun updateTabVisuals() {
        overviewContainer.visibility = if (activeTab == Tab.OVERVIEW) View.VISIBLE else View.GONE
        rulesContainer.visibility = if (activeTab == Tab.RULES) View.VISIBLE else View.GONE
        logsContainer.visibility = if (activeTab == Tab.LOGS) View.VISIBLE else View.GONE

        val pairs = listOf(
            Tab.OVERVIEW to overviewTabBtn,
            Tab.RULES to rulesTabBtn,
            Tab.LOGS to logsTabBtn
        )
        for ((tab, btn) in pairs) {
            if (tab == activeTab) {
                btn.setTextColor(Palette.gold)
                btn.background = pillDrawable(Palette.bgTabActive, Palette.borderSoft, 10)
            } else {
                btn.setTextColor(Palette.textSecondary)
                btn.background = null
            }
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
            addView(infoRow("Active Hook", hookValueView, "Java + Native isValid + HTTP Mock"))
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

    private fun buildRulesTab(): LinearLayout {
        ruleFormHeading = sectionHeading("Add HTTP Mock Rule")

        ruleSyncHintView = TextView(this).apply {
            textSize = 12f
            setTextColor(Palette.gold)
            setPadding(0, 0, 0, dp(12))
        }

        urlPatternInput = styledEditText(
            hint = "URL or wildcard (e.g. *api.example.com/verify*)",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            singleLine = true
        )

        statusCodeInput = styledEditText(
            hint = "200",
            inputType = InputType.TYPE_CLASS_NUMBER,
            singleLine = true
        ).apply {
            setText("200")
        }

        contentTypeInput = styledEditText(
            hint = "application/json",
            inputType = InputType.TYPE_CLASS_TEXT,
            singleLine = true
        ).apply {
            setText("application/json")
        }

        responseBodyInput = styledEditText(
            hint = "{\"status\":\"ok\",\"valid\":true}",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            singleLine = false
        ).apply {
            typeface = Typeface.MONOSPACE
            minLines = 3
            maxLines = 7
            gravity = Gravity.TOP or Gravity.START
        }

        val statusCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.34f).apply {
                marginEnd = dp(8)
            }
            addView(fieldLabel("Status Code"))
            addView(statusCodeInput)
        }

        val typeCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.66f)
            addView(fieldLabel("Content-Type"))
            addView(contentTypeInput)
        }

        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginTop(10)
            addView(statusCol)
            addView(typeCol)
        }

        saveRuleButton = styledButton(
            label = "Save Rule",
            fillColor = Palette.gold,
            strokeColor = Palette.gold,
            textColor = Palette.inkDark,
            rippleColor = Palette.rippleDark,
            iconRes = 0
        ).apply {
            setOnClickListener { handleSaveRule() }
        }

        cancelRuleEditButton = styledButton(
            label = "Cancel Edit",
            fillColor = Palette.bgSecondary,
            strokeColor = Palette.borderSoft,
            textColor = Palette.textPrimary,
            rippleColor = Palette.rippleLight,
            iconRes = 0
        ).apply {
            visibility = View.GONE
            setOnClickListener { resetRuleForm() }
        }

        val formCard = cardContainer().apply {
            addView(ruleFormHeading)
            addView(ruleSyncHintView)
            addView(fieldLabel("Target URL Pattern"))
            addView(urlPatternInput)
            addView(metaRow)
            addView(fieldLabel("Custom Response Body"), marginTop(10))
            addView(responseBodyInput)
            addView(saveRuleButton, marginTop(14))
            addView(cancelRuleEditButton, marginTop(8))
        }

        rulesListHeading = sectionHeading("Saved Rules (0)")
        rulesListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val listCard = cardContainer().apply {
            addView(rulesListHeading)
            addView(rulesListContainer)
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(formCard)
            addView(listCard, marginTop(14))
        }
    }

    private fun fieldLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Palette.textSecondary)
        setPadding(0, 0, 0, dp(5))
    }

    private fun styledEditText(hint: String, inputType: Int, singleLine: Boolean): EditText =
        EditText(this).apply {
            this.hint = hint
            this.inputType = inputType
            isSingleLine = singleLine
            textSize = 13f
            setTextColor(Palette.textPrimary)
            setHintTextColor(Palette.textHint)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = pillDrawable(Palette.bgSecondary, Palette.borderSoft, 12)
        }

    private fun handleSaveRule() {
        val pattern = urlPatternInput.text.toString().trim()
        if (pattern.isEmpty()) {
            Toast.makeText(this, "Enter a URL pattern", Toast.LENGTH_SHORT).show()
            return
        }
        val code = statusCodeInput.text.toString().trim().toIntOrNull()?.coerceIn(100, 599) ?: 200
        val contentType = contentTypeInput.text.toString().trim().ifEmpty { "application/json" }
        val body = responseBodyInput.text.toString()

        val updated = currentRules.toMutableList()
        val editId = editingRuleId
        if (editId == null) {
            updated.add(
                0,
                MockRuleStore.Rule(
                    id = MockRuleStore.newId(),
                    enabled = true,
                    urlPattern = pattern,
                    statusCode = code,
                    contentType = contentType,
                    responseBody = body
                )
            )
        } else {
            val idx = updated.indexOfFirst { it.id == editId }
            val existingEnabled = if (idx >= 0) updated[idx].enabled else true
            val newRule = MockRuleStore.Rule(
                id = editId,
                enabled = existingEnabled,
                urlPattern = pattern,
                statusCode = code,
                contentType = contentType,
                responseBody = body
            )
            if (idx >= 0) updated[idx] = newRule else updated.add(0, newRule)
        }

        val synced = MockRuleStore.save(this, boundService, updated)
        resetRuleForm()
        refreshRules()
        val note = if (synced) "Rule saved & synced" else "Rule saved locally"
        Toast.makeText(this, note, Toast.LENGTH_SHORT).show()
    }

    private fun resetRuleForm() {
        editingRuleId = null
        ruleFormHeading.text = "Add HTTP Mock Rule"
        saveRuleButton.text = "Save Rule"
        cancelRuleEditButton.visibility = View.GONE
        urlPatternInput.setText("")
        statusCodeInput.setText("200")
        contentTypeInput.setText("application/json")
        responseBodyInput.setText("")
    }

    private fun startEditRule(rule: MockRuleStore.Rule) {
        editingRuleId = rule.id
        ruleFormHeading.text = "Edit Mock Rule"
        saveRuleButton.text = "Update Rule"
        cancelRuleEditButton.visibility = View.VISIBLE
        urlPatternInput.setText(rule.urlPattern)
        statusCodeInput.setText(rule.statusCode.toString())
        contentTypeInput.setText(rule.contentType)
        responseBodyInput.setText(rule.responseBody)
    }

    private fun refreshRules() {
        currentRules = MockRuleStore.load(this, boundService)
        rulesTabBtn.text = "Rules (${currentRules.size})"
        rulesListHeading.text = "Saved Rules (${currentRules.size})"

        if (boundService != null) {
            ruleSyncHintView.setTextColor(Palette.emeraldText)
            ruleSyncHintView.text = "Synced via Vector RemotePreferences (live in scoped apps)."
        } else {
            ruleSyncHintView.setTextColor(Palette.gold)
            ruleSyncHintView.text = "Saved locally. Enable ZypherNC in Vector Manager to sync rules."
        }

        rulesListContainer.removeAllViews()
        if (currentRules.isEmpty()) {
            val emptyBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(20), dp(12), dp(20))
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_sparkle)
                    layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
                })
                addView(TextView(this@MainActivity).apply {
                    text = "No HTTP mock rules yet"
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Palette.textPrimary)
                    setPadding(0, dp(8), 0, dp(4))
                })
                addView(TextView(this@MainActivity).apply {
                    text = "Add a URL pattern and response above to intercept URL.openConnection()."
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    setTextColor(Palette.textSecondary)
                })
            }
            rulesListContainer.addView(emptyBox)
            return
        }

        currentRules.forEachIndexed { index, rule ->
            if (index > 0) rulesListContainer.addView(rowDivider())
            rulesListContainer.addView(buildRuleRow(rule))
        }
    }

    private fun buildRuleRow(rule: MockRuleStore.Rule): LinearLayout {
        val toggleChip = TextView(this).apply {
            text = if (rule.enabled) "ON" else "OFF"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(4), dp(10), dp(4))
            if (rule.enabled) {
                setTextColor(Palette.emeraldText)
                background = pillDrawable(Palette.emeraldBg, Palette.emeraldBorder, 999)
            } else {
                setTextColor(Palette.textSecondary)
                background = pillDrawable(Palette.bgSecondary, Palette.borderPlum, 999)
            }
            setOnClickListener {
                val updated = currentRules.map {
                    if (it.id == rule.id) it.copy(enabled = !it.enabled) else it
                }
                MockRuleStore.save(this@MainActivity, boundService, updated)
                refreshRules()
            }
        }

        val statusChip = TextView(this).apply {
            text = "HTTP ${rule.statusCode}"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.gold)
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = pillDrawable(Palette.amberBg, Palette.amberBorder, 999)
        }

        val editAction = TextView(this).apply {
            text = "Edit"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.textPrimary)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = pillDrawable(Palette.bgSecondary, Palette.borderSoft, 8)
            setOnClickListener { startEditRule(rule) }
        }

        val deleteAction = TextView(this).apply {
            text = "Delete"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.crimsonText)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = pillDrawable(Palette.crimsonBg, Palette.crimsonBorder, 8)
            setOnClickListener {
                val updated = currentRules.filterNot { it.id == rule.id }
                if (editingRuleId == rule.id) resetRuleForm()
                MockRuleStore.save(this@MainActivity, boundService, updated)
                refreshRules()
            }
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(toggleChip)
            addView(statusChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            })
            addView(spacer)
            addView(editAction, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
            addView(deleteAction)
        }

        val urlView = TextView(this).apply {
            text = rule.urlPattern
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(Palette.textPrimary)
            setTextIsSelectable(true)
            setPadding(0, dp(8), 0, dp(4))
        }

        val previewView = TextView(this).apply {
            val bodyPreview = rule.responseBody.replace('\n', ' ').ifBlank { "(empty body)" }
            text = "${rule.contentType} | $bodyPreview"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Palette.textSecondary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(12))
            addView(topRow)
            addView(urlView)
            addView(previewView)
        }
    }

    private fun buildLogsTab(): LinearLayout {
        logsCountSummary = TextView(this).apply {
            text = "Cached Logs"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.gold)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        loggingToggleChip = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(5), dp(12), dp(5))
            setOnClickListener {
                val updated = currentLogConfig.copy(enabled = !currentLogConfig.enabled)
                saveAndApplyLogConfig(updated)
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(logsCountSummary)
            addView(loggingToggleChip)
        }

        checklistDropdownBtn = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.textPrimary)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = pillDrawable(Palette.bgSecondary, Palette.borderSoft, 12)
            setOnClickListener {
                checklistExpanded = !checklistExpanded
                updateChecklistDropdownVisuals()
            }
        }

        checklistPanel = buildChecklistPanel().apply {
            visibility = View.GONE
        }

        logSearchInput = styledEditText(
            hint = "Search logs (URL, symbol, class, process)...",
            inputType = InputType.TYPE_CLASS_TEXT,
            singleLine = true
        ).apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    logSearchQuery = s?.toString()?.trim().orEmpty()
                    renderLogEntries()
                }
            })
        }

        val levelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(8))
        }

        val levelFilters = listOf(
            null to "All",
            "I" to "Info",
            "W" to "Warn",
            "E" to "Error"
        )
        for ((index, pair) in levelFilters.withIndex()) {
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
            levelRow.addView(chip, lp)
        }
        updateFilterVisuals()

        val catRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val catFilters = listOf(
            null to "All Sources",
            LogStore.CAT_JAVA to "Java",
            LogStore.CAT_NATIVE to "Native",
            LogStore.CAT_HTTP_MOCK to "HTTP Mock",
            LogStore.CAT_HTTP_RAW to "HTTP Raw",
            LogStore.CAT_LIBS to "Libs",
            LogStore.CAT_SERVICE to "Service"
        )
        for ((index, pair) in catFilters.withIndex()) {
            val (cat, label) = pair
            val chip = TextView(this).apply {
                text = label
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener {
                    activeCategoryFilter = cat
                    updateCategoryFilterVisuals()
                    renderLogEntries()
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (index > 0) marginStart = dp(8)
            }
            categoryFilterViews[cat] = chip
            catRow.addView(chip, lp)
        }
        updateCategoryFilterVisuals()

        val catScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, dp(12))
            addView(catRow)
        }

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
            addView(headerRow)
            addView(checklistDropdownBtn, marginTop(10))
            addView(checklistPanel, marginTop(8))
            addView(logSearchInput, marginTop(10))
            addView(levelRow)
            addView(catScroll)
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

    private fun buildChecklistPanel(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = pillDrawable(Palette.bgHeader, Palette.borderSoft, 14)
        }

        MockRuleStore.ALL_CATEGORY_SPECS.forEachIndexed { index, (key, title, desc) ->
            if (index > 0) container.addView(rowDivider())

            val checkBadge = TextView(this).apply {
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
            }
            checklistIndicators[key] = checkBadge

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10)
                }
                addView(TextView(this@MainActivity).apply {
                    text = title
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Palette.textPrimary)
                })
                addView(TextView(this@MainActivity).apply {
                    text = desc
                    textSize = 11.5f
                    setTextColor(Palette.textSecondary)
                })
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), dp(9), dp(2), dp(9))
                addView(checkBadge)
                addView(textCol)
                setOnClickListener {
                    val nextCats = currentLogConfig.categories.toMutableSet()
                    if (!nextCats.add(key)) nextCats.remove(key)
                    saveAndApplyLogConfig(currentLogConfig.copy(categories = nextCats))
                }
            }
            container.addView(row)
        }
        return container
    }

    private fun saveAndApplyLogConfig(config: MockRuleStore.LogConfig) {
        currentLogConfig = config
        MockRuleStore.saveLogConfig(this, boundService, config)
        updateChecklistDropdownVisuals()
    }

    private fun refreshLogConfig() {
        currentLogConfig = MockRuleStore.loadLogConfig(this, boundService)
        updateChecklistDropdownVisuals()
    }

    private fun updateChecklistDropdownVisuals() {
        if (currentLogConfig.enabled) {
            loggingToggleChip.text = "Logging: ON"
            loggingToggleChip.setTextColor(Palette.emeraldText)
            loggingToggleChip.background = pillDrawable(Palette.emeraldBg, Palette.emeraldBorder, 999)
        } else {
            loggingToggleChip.text = "Logging: OFF"
            loggingToggleChip.setTextColor(Palette.crimsonText)
            loggingToggleChip.background = pillDrawable(Palette.crimsonBg, Palette.crimsonBorder, 999)
        }

        val activeCount = currentLogConfig.categories.size
        val totalCount = MockRuleStore.ALL_CATEGORY_SPECS.size
        val arrow = if (checklistExpanded) "▲" else "▼"
        checklistDropdownBtn.text = "Log Sources Checklist ($activeCount/$totalCount)  $arrow"
        checklistPanel.visibility = if (checklistExpanded) View.VISIBLE else View.GONE

        for ((key, badge) in checklistIndicators) {
            val checked = key in currentLogConfig.categories
            if (checked) {
                badge.text = "✓"
                badge.setTextColor(Palette.inkDark)
                badge.background = pillDrawable(Palette.gold, Palette.gold, 7)
            } else {
                badge.text = ""
                badge.background = pillDrawable(Palette.bgSecondary, Palette.borderSoft, 7)
            }
        }
    }

    private fun updateCategoryFilterVisuals() {
        for ((cat, chip) in categoryFilterViews) {
            val selected = cat == activeCategoryFilter
            if (selected) {
                chip.setTextColor(Palette.inkDark)
                chip.background = pillDrawable(Palette.gold, Palette.gold, 999)
            } else {
                chip.setTextColor(Palette.textSecondary)
                chip.background = pillDrawable(Palette.bgSecondary, Palette.borderPlum, 999)
            }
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

    private fun filteredLogs(): List<LogStore.Entry> = cachedLogs.filter { entry ->
        (activeLevelFilter == null || entry.level == activeLevelFilter) &&
            (activeCategoryFilter == null || entry.category == activeCategoryFilter) &&
            (logSearchQuery.isEmpty() ||
                entry.message.contains(logSearchQuery, ignoreCase = true) ||
                entry.process.contains(logSearchQuery, ignoreCase = true))
    }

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

        val catLabel = when (entry.category) {
            LogStore.CAT_NATIVE -> "NATV"
            LogStore.CAT_HTTP_MOCK -> "MOCK"
            LogStore.CAT_HTTP_RAW -> "HTTP"
            LogStore.CAT_LIBS -> "LIBS"
            LogStore.CAT_SERVICE -> "SVC"
            else -> "JAVA"
        }

        val catChip = TextView(this).apply {
            text = catLabel
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.gold)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = pillDrawable(Palette.bgSecondary, Palette.borderSoft, 6)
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
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(levelChip)
            addView(catChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            })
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

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(12), dp(4), dp(12))
            addView(metaRow)
            addView(messageView)
        }

        if (entry.category == LogStore.CAT_HTTP_RAW && entry.message.startsWith("HTTP ")) {
            val capturedUrl = entry.message.removePrefix("HTTP ").trim()
            val quickMockBtn = TextView(this).apply {
                text = "+ Create Mock Rule"
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Palette.inkDark)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = pillDrawable(Palette.gold, Palette.gold, 8)
                setOnClickListener {
                    resetRuleForm()
                    urlPatternInput.setText(capturedUrl)
                    switchTab(Tab.RULES)
                }
            }
            row.addView(
                quickMockBtn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(8)
                }
            )
        }

        return row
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
        if (iconRes != 0) {
            val icon = ContextCompat.getDrawable(this@MainActivity, iconRes)
            icon?.setBounds(0, 0, dp(18), dp(18))
            setCompoundDrawables(icon, null, null, null)
            compoundDrawablePadding = dp(8)
        }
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
        refreshRules()
        refreshLogConfig()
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
        boundService = service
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
            refreshRules()
            refreshLogConfig()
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
