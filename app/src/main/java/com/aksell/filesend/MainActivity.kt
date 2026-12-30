package com.aksell.filesend

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var pal: Palette

    private var selectedUri: Uri? = null
    private var selectedName: String = ""
    private var selectedSize: Long = -1

    private lateinit var pickPanel: LinearLayout
    private lateinit var uploadPanel: LinearLayout
    private lateinit var linkPanel: LinearLayout
    private lateinit var errorTv: TextView
    private lateinit var selectedCard: LinearLayout
    private lateinit var selectedNameTv: TextView
    private lateinit var selectedSizeTv: TextView
    private lateinit var startBtn: Button

    private lateinit var circles: List<TextView>
    private lateinit var stepLabels: List<TextView>
    private lateinit var bar1: StepBarView
    private lateinit var bar2: StepBarView

    private lateinit var uploadNameTv: TextView
    private lateinit var uploadSizeTv: TextView
    private lateinit var percentTv: TextView
    private lateinit var progressTrack: FrameLayout
    private lateinit var progressFill: View
    private lateinit var speedTv: TextView
    private lateinit var etaTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var webContainer: FrameLayout

    private lateinit var linkTv: TextView
    private lateinit var linkWarnTv: TextView
    private lateinit var autoDeleteTv: TextView

    private lateinit var historyBox: LinearLayout
    private lateinit var moreBtn: Button
    private var showAllHistory = false
    private var myListener: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pal = Palette(this)
        setContentView(buildUi())
        myListener = { runOnUiThread { render() } }
        UiState.listener = myListener
        handleShareIntent(intent)
        requestNotificationPermission()
        // Delete anything whose 12 hours passed while the app was closed.
        if (HistoryStore.overdue(this).isNotEmpty()) {
            startServiceAction(UploadService.ACTION_DELETE_OVERDUE, null)
        }
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
        attachWebView()
    }

    override fun onDestroy() {
        if (UiState.listener === myListener) UiState.listener = null
        UiState.engine?.detach()
        super.onDestroy()
    }

    private fun attachWebView() {
        if (!::webContainer.isInitialized) return
        if (UiState.step != 2) return
        val engine = UiState.engine ?: return
        if (engine.currentWebView() == null) {
            // Service may not have created it yet; retry shortly.
            webContainer.postDelayed({ attachWebView() }, 500)
            return
        }
        engine.attachTo(webContainer, this)
    }

    // ---------------- UI construction ----------------

    private fun lp(
        w: Int = ViewGroup.LayoutParams.MATCH_PARENT,
        h: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        top: Int = 0, bottom: Int = 0, start: Int = 0, end: Int = 0, weight: Float = 0f
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(w, h, weight).apply {
        setMargins(dp(start), dp(top), dp(end), dp(bottom))
        // setMargins is physical; RTL start/end handled by marginStart/End below
        marginStart = dp(start)
        marginEnd = dp(end)
    }

    private fun tv(
        text: String, sizeSp: Float, color: Int,
        bold: Boolean = false, gravity: Int = Gravity.START
    ): TextView = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        this.gravity = gravity
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun btn(text: String, bg: Int, fg: Int, sizeSp: Float = 16f): Button =
        Button(this).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(fg)
            setTypeface(typeface, Typeface.BOLD)
            background = rounded(bg, 15f, this@MainActivity)
            isAllCaps = false
            stateListAnimator = null
        }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bg)
        }
        root.addView(buildHeader())

        pickPanel = buildPickPanel()
        uploadPanel = buildUploadPanel()
        linkPanel = buildLinkPanel()
        root.addView(pickPanel)
        root.addView(uploadPanel)
        root.addView(linkPanel)
        root.addView(buildHistory())

        // v0.1.2: Picofile page hidden again (clean approved screen), but
        // the WebView stays ATTACHED to the window at full size behind the
        // opaque UI with alpha 0 — never GONE/INVISIBLE/detached, which is
        // what likely throttled it in v0.1.0 (stuck at 0%). Behind the
        // ScrollView it cannot intercept touches.
        webContainer = FrameLayout(this).apply {
            alpha = 0f
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val frame = FrameLayout(this)
        frame.addView(
            webContainer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        frame.addView(ScrollView(this).apply {
            setBackgroundColor(pal.bg)
            addView(root)
        })
        return frame
    }

    private fun buildHeader(): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.RIGHT_LEFT,
                intArrayOf(Color.parseColor("#6D4BD8"), Color.parseColor("#2563EB"))
            )
            setPadding(dp(20), dp(24), dp(20), dp(18))
        }
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(tv("ارسال فایل", 25f, Color.WHITE, bold = true))
        titles.addView(tv("آپلود کن، لینک بگیر", 13f, Color.argb(225, 255, 255, 255)).apply {
            layoutParams = lp(top = 5)
        })
        titleRow.addView(titles, lp(w = 0, weight = 1f))
        titleRow.addView(tv("📤", 27f, Color.WHITE, gravity = Gravity.CENTER).apply {
            background = rounded(Color.argb(46, 255, 255, 255), 17f, this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
        })
        header.addView(titleRow)

        // Dynamic digital 3-step stepper
        val steps = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            layoutParams = lp(top = 22)
        }
        val icons = listOf("📁", "⬆️", "🔗")
        val labels = listOf("انتخاب فایل", "آپلود", "دریافت فایل")
        val circleList = ArrayList<TextView>()
        val labelList = ArrayList<TextView>()
        for (i in 0..2) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val circle = tv(icons[i], 16f, Color.WHITE, gravity = Gravity.CENTER).apply {
                background = oval(Color.argb(46, 255, 255, 255))
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            }
            val label = tv(labels[i], 11f, Color.WHITE, bold = true, gravity = Gravity.CENTER).apply {
                layoutParams = lp(top = 7)
            }
            col.addView(circle)
            col.addView(label)
            circleList.add(circle)
            labelList.add(label)
            steps.addView(col)
            if (i < 2) {
                val bar = StepBarView(this)
                bar.layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                    marginStart = dp(7)
                    marginEnd = dp(7)
                }
                if (i == 0) bar1 = bar else bar2 = bar
                steps.addView(bar)
            }
        }
        circles = circleList
        stepLabels = labelList
        header.addView(steps)
        return header
    }

    private fun buildPickPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(8))
        }
        errorTv = tv("", 13f, pal.red, gravity = Gravity.CENTER).apply {
            visibility = View.GONE
            layoutParams = lp(bottom = 12)
        }
        panel.addView(errorTv)

        val square = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = roundedStroke(pal.surfaceMuted, pal.accent, 24f, this@MainActivity, dash = true)
            setPadding(dp(16), dp(26), dp(16), dp(20))
        }
        square.addView(tv("⬆️", 32f, Color.WHITE, gravity = Gravity.CENTER).apply {
            background = rounded(pal.accent, 22f, this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(dp(66), dp(66))
        })
        square.addView(tv("فایل رو از کجا انتخاب می‌کنی؟", 19f, pal.text, bold = true, gravity = Gravity.CENTER).apply {
            layoutParams = lp(top = 15)
        })
        val pickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = lp(top = 18)
        }
        pickRow.addView(btn("🖼️ از گالری", pal.accent, Color.WHITE, 15f).apply {
            layoutParams = lp(w = 0, h = dp(52), weight = 1f, end = 5)
            setOnClickListener { pickFile(gallery = true) }
        })
        pickRow.addView(btn("📁 از فایل‌ها", pal.greenBright, Color.WHITE, 15f).apply {
            layoutParams = lp(w = 0, h = dp(52), weight = 1f, start = 5)
            setOnClickListener { pickFile(gallery = false) }
        })
        square.addView(pickRow)
        square.addView(
            tv(
                "فیلم و کلیپ و عکس از گالری\nسند، زیپ و بقیه فایل‌ها از فایل‌ها",
                11f, pal.muted, gravity = Gravity.CENTER
            ).apply { layoutParams = lp(top = 12) }
        )
        panel.addView(square)

        selectedCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(pal.surfaceMuted, 17f, this@MainActivity)
            setPadding(dp(13), dp(13), dp(13), dp(13))
            layoutParams = lp(top = 14)
            visibility = View.GONE
        }
        selectedCard.addView(tv("📄", 21f, Color.WHITE, gravity = Gravity.CENTER).apply {
            background = rounded(pal.greenBright, 14f, this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        })
        val nameCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = lp(w = 0, weight = 1f, start = 12)
        }
        selectedNameTv = tv("", 15f, pal.text, bold = true).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.LEFT
        }
        selectedSizeTv = tv("", 11f, pal.muted).apply { layoutParams = lp(top = 4) }
        nameCol.addView(selectedNameTv)
        nameCol.addView(selectedSizeTv)
        selectedCard.addView(nameCol)
        selectedCard.addView(tv("✓", 18f, pal.green, bold = true))
        panel.addView(selectedCard)

        startBtn = btn("شروع آپلود", pal.greenBright, Color.WHITE, 17f).apply {
            layoutParams = lp(h = dp(56), top = 14)
            visibility = View.GONE
            setOnClickListener { startUpload() }
        }
        panel.addView(startBtn)

        panel.addView(
            tv(
                "از برنامه‌های دیگه هم می‌شه:\nروی فایل بزن، اشتراک‌گذاری رو انتخاب کن، بعد «ارسال فایل» رو بزن.",
                12f, pal.muted, gravity = Gravity.CENTER
            ).apply {
                background = rounded(pal.surfaceMuted, 15f, this@MainActivity)
                setPadding(dp(13), dp(13), dp(13), dp(13))
                layoutParams = lp(top = 14)
            }
        )
        return panel
    }

    private fun buildUploadPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(8))
            visibility = View.GONE
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(pal.surfaceMuted, 18f, this@MainActivity)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        uploadNameTv = tv("", 15f, pal.text, bold = true).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.LEFT
        }
        uploadSizeTv = tv("", 12f, pal.muted).apply { layoutParams = lp(top = 6) }
        card.addView(uploadNameTv)
        card.addView(uploadSizeTv)
        panel.addView(card)

        percentTv = tv("۰٪", 48f, pal.green, bold = true, gravity = Gravity.CENTER).apply {
            layoutParams = lp(top = 34)
        }
        panel.addView(percentTv)

        progressTrack = FrameLayout(this).apply {
            background = rounded(pal.surfaceMuted, 99f, this@MainActivity)
            clipToOutline = true
            layoutParams = lp(h = dp(15), top = 14)
        }
        progressFill = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    Color.parseColor("#16A34A"),
                    Color.parseColor("#22C55E"),
                    Color.parseColor("#86EFAC")
                )
            ).apply { cornerRadius = dp(99).toFloat() }
            layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        progressTrack.addView(progressFill)
        // moving shine over the green bar
        val shine = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.TRANSPARENT, Color.argb(140, 255, 255, 255), Color.TRANSPARENT)
            )
            layoutParams = FrameLayout.LayoutParams(dp(80), ViewGroup.LayoutParams.MATCH_PARENT)
        }
        progressTrack.addView(shine)
        progressTrack.post {
            ObjectAnimator.ofFloat(shine, "translationX", -dp(90).toFloat(), progressTrack.width.toFloat()).apply {
                duration = 1100
                repeatCount = ValueAnimator.INFINITE
                start()
            }
        }
        panel.addView(progressTrack)

        val infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = lp(top = 11)
        }
        speedTv = tv("", 12f, pal.muted).apply { layoutParams = lp(w = 0, weight = 1f) }
        etaTv = tv("", 12f, pal.muted, gravity = Gravity.END).apply { layoutParams = lp(w = 0, weight = 1f) }
        infoRow.addView(speedTv)
        infoRow.addView(etaTv)
        panel.addView(infoRow)

        statusTv = tv("", 14f, pal.text, bold = true, gravity = Gravity.CENTER).apply {
            layoutParams = lp(top = 18)
        }
        panel.addView(statusTv)

        panel.addView(
            tv(
                "تا وقتی اپ بازه آپلود جلو می‌ره.\nاگه اپ رو ببندی یا صفحه خاموش بشه، ممکنه آپلود بایسته؛ این بخش هنوز تست نشده.",
                13f, pal.muted, gravity = Gravity.CENTER
            ).apply { layoutParams = lp(top = 20) }
        )
        panel.addView(btn("لغو آپلود", pal.surface, pal.text, 15f).apply {
            background = roundedStroke(pal.surface, pal.border, 16f, this@MainActivity)
            layoutParams = lp(h = dp(52), top = 26)
            setOnClickListener { startServiceAction(UploadService.ACTION_CANCEL, null) }
        })
        return panel
    }

    private fun buildLinkPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(8))
            visibility = View.GONE
        }
        panel.addView(tv("✅", 50f, pal.text, gravity = Gravity.CENTER))
        panel.addView(tv("لینک آماده‌ست", 23f, pal.text, bold = true, gravity = Gravity.CENTER).apply {
            layoutParams = lp(top = 6, bottom = 22)
        })
        linkTv = tv("", 12f, pal.text).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.LEFT
            background = roundedStroke(pal.surfaceMuted, pal.greenBright, 15f, this@MainActivity)
            setPadding(dp(14), dp(15), dp(14), dp(15))
        }
        panel.addView(linkTv)
        panel.addView(btn("📋 کپی لینک", pal.greenBright, Color.WHITE, 18f).apply {
            layoutParams = lp(h = dp(58), top = 12)
            setOnClickListener {
                val link = currentResult()?.pageLink
                if (!link.isNullOrBlank()) copyText(link)
            }
        })
        panel.addView(btn("ارسال برای AI", pal.surface, pal.text, 15f).apply {
            background = roundedStroke(pal.surface, pal.border, 16f, this@MainActivity)
            layoutParams = lp(h = dp(54), top = 10)
            setOnClickListener {
                val link = currentResult()?.pageLink
                if (!link.isNullOrBlank()) shareText(link)
            }
        })
        linkWarnTv = tv("", 12f, pal.orange, gravity = Gravity.CENTER).apply {
            visibility = View.GONE
            layoutParams = lp(top = 12)
        }
        panel.addView(linkWarnTv)

        val autoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(pal.surfaceMuted, 14f, this@MainActivity)
            setPadding(dp(14), dp(13), dp(14), dp(13))
            layoutParams = lp(top = 16)
        }
        autoRow.addView(tv("حذف خودکار", 13f, pal.text).apply { layoutParams = lp(w = 0, weight = 1f) })
        autoDeleteTv = tv("دوازده ساعت دیگه", 13f, pal.text, bold = true, gravity = Gravity.END)
        autoRow.addView(autoDeleteTv)
        panel.addView(autoRow)

        panel.addView(btn("🗑️ حذف فایل همین حالا", Color.argb(20, 220, 38, 38), pal.red, 16f).apply {
            background = roundedStroke(
                Color.argb(20, 220, 38, 38), Color.argb(115, 220, 38, 38), 16f, this@MainActivity
            )
            layoutParams = lp(h = dp(54), top = 12)
            setOnClickListener {
                currentResult()?.let { confirmDelete(it) }
            }
        })
        panel.addView(btn("ارسال یه فایل دیگه", pal.accent, Color.WHITE, 15f).apply {
            layoutParams = lp(h = dp(52), top = 12)
            setOnClickListener {
                selectedUri = null
                UiState.resetToPick()
                render()
            }
        })
        return panel
    }

    private fun buildHistory(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(20))
            layoutParams = lp(top = 12)
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        head.addView(tv("تاریخچه", 17f, pal.text, bold = true).apply { layoutParams = lp(w = 0, weight = 1f) })
        head.addView(tv("وضعیت انقضای لینک‌ها", 11f, pal.muted, gravity = Gravity.END))
        section.addView(head)
        historyBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        section.addView(historyBox)
        moreBtn = btn("بیشتر", pal.surface, pal.text, 14f).apply {
            background = roundedStroke(pal.surface, pal.border, 14f, this@MainActivity)
            layoutParams = lp(h = dp(46), top = 12)
            setOnClickListener {
                showAllHistory = !showAllHistory
                renderHistory()
            }
        }
        section.addView(moreBtn)
        return section
    }

    // ---------------- rendering ----------------

    private fun render() {
        if (!::pickPanel.isInitialized) return
        val step = UiState.step
        pickPanel.visibility = if (step == 1) View.VISIBLE else View.GONE
        uploadPanel.visibility = if (step == 2) View.VISIBLE else View.GONE
        linkPanel.visibility = if (step == 3) View.VISIBLE else View.GONE

        for (i in 0..2) {
            val n = i + 1
            circles[i].background = oval(
                when {
                    n < step -> pal.greenBright
                    n == step -> Color.WHITE
                    else -> Color.argb(46, 255, 255, 255)
                }
            )
            stepLabels[i].alpha = if (n == step) 1f else 0.78f
        }
        bar1.green = step >= 2
        bar2.green = step >= 3

        // pick panel
        val err = UiState.error
        errorTv.visibility = if (step == 1 && !err.isNullOrBlank()) View.VISIBLE else View.GONE
        errorTv.text = err ?: ""
        val hasSel = selectedUri != null
        selectedCard.visibility = if (hasSel) View.VISIBLE else View.GONE
        startBtn.visibility = if (hasSel) View.VISIBLE else View.GONE
        if (hasSel) {
            selectedNameTv.text = selectedName
            selectedSizeTv.text =
                if (selectedSize >= 0) "${Format.faSize(selectedSize)}، آماده آپلود" else "آماده آپلود"
        }

        // upload panel
        uploadNameTv.text = UiState.fileName
        uploadSizeTv.text =
            if (UiState.fileSize >= 0) Format.faSize(UiState.fileSize) else "در حال آپلود"
        percentTv.text = Format.fa("${UiState.percent}٪")
        progressTrack.post {
            val w = (progressTrack.width * UiState.percent / 100).coerceAtLeast(0)
            progressFill.layoutParams = FrameLayout.LayoutParams(w, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        speedTv.text = Format.faSpeed(UiState.speedBps)
        etaTv.text = Format.faEta(UiState.etaSec)
        statusTv.text = UiState.status
        if (step == 2) attachWebView()

        // link panel
        val result = currentResult()
        if (result != null) {
            linkTv.text = result.pageLink
            val badge = Format.expiryBadge(result.status, result.expiresAt)
            autoDeleteTv.text = when (badge.kind) {
                Format.BadgeKind.GREEN -> badge.text.replace("مانده", "دیگه")
                Format.BadgeKind.ORANGE -> "کمتر از یک ساعت دیگه"
                Format.BadgeKind.RED -> "منقضی شده"
                Format.BadgeKind.GRAY -> "حذف شده"
            }
            val warn = UiState.error
            linkWarnTv.visibility = if (step == 3 && !warn.isNullOrBlank()) View.VISIBLE else View.GONE
            linkWarnTv.text = warn ?: ""
        }

        renderHistory()
    }

    private fun renderHistory() {
        if (!::historyBox.isInitialized) return
        historyBox.removeAllViews()
        val items = HistoryStore.load(this)
        if (items.isEmpty()) {
            historyBox.addView(
                tv("هنوز فایلی ارسال نکردی.", 12f, pal.muted, gravity = Gravity.CENTER)
                    .apply { layoutParams = lp(top = 14) }
            )
            moreBtn.visibility = View.GONE
            return
        }
        val visible = if (showAllHistory) items else items.take(2)
        visible.forEach { historyBox.addView(historyRow(it)) }
        moreBtn.visibility = if (items.size > 2) View.VISIBLE else View.GONE
        moreBtn.text = if (showAllHistory) "کمتر" else "بیشتر"
    }

    private fun historyRow(item: HistItem): View {
        val badge = Format.expiryBadge(item.status, item.expiresAt)
        val badgeColor = when (badge.kind) {
            Format.BadgeKind.GREEN -> pal.green
            Format.BadgeKind.ORANGE -> pal.orange
            Format.BadgeKind.RED -> pal.red
            Format.BadgeKind.GRAY -> pal.muted
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(pal.surfaceMuted, 15f, this@MainActivity)
            setPadding(dp(11), dp(11), dp(11), dp(11))
            layoutParams = lp(top = 9)
            if (badge.kind == Format.BadgeKind.RED || badge.kind == Format.BadgeKind.GRAY) alpha = 0.72f
            setOnClickListener {
                when {
                    item.status == "deleted" -> toast("این فایل حذف شده.")
                    Format.isExpired(item.status, item.expiresAt) -> toast("این لینک منقضی شده.")
                    else -> copyText(item.pageLink)
                }
            }
        }
        row.addView(tv(Format.typeIcon(item.name), 21f, pal.text))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = lp(w = 0, weight = 1f, start = 10, end = 8)
        }
        col.addView(tv(item.name, 13f, pal.text, bold = true).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.LEFT
        })
        col.addView(tv(Format.dayTime(item.uploadedAt), 11f, pal.muted).apply {
            layoutParams = lp(top = 4)
        })
        row.addView(col)
        row.addView(tv(badge.text, 10f, badgeColor, bold = true).apply {
            background = rounded(
                Color.argb(40, Color.red(badgeColor), Color.green(badgeColor), Color.blue(badgeColor)),
                99f, this@MainActivity
            )
            setPadding(dp(8), dp(5), dp(8), dp(5))
        })
        if (item.status == "active") {
            row.addView(Button(this).apply {
                text = "🗑️"
                textSize = 15f
                isAllCaps = false
                stateListAnimator = null
                background = rounded(Color.argb(30, 220, 38, 38), 11f, this@MainActivity)
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                    marginStart = dp(8)
                }
                setOnClickListener { confirmDelete(item) }
            })
        }
        return row
    }

    private fun currentResult(): HistItem? {
        val id = UiState.resultId ?: return null
        return HistoryStore.find(this, id)
    }

    // ---------------- actions ----------------

    private fun pickFile(gallery: Boolean) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            if (gallery) {
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
            }
        }
        startActivityForResult(intent, if (gallery) 11 else 12)
    }

    @Deprecated("framework-only, no AndroidX result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: Exception) {
            // grant may be temporary only; upload starts right away
        }
        setSelected(uri)
        render()
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (uri != null) setSelected(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                if (!uris.isNullOrEmpty()) {
                    setSelected(uris[0])
                    if (uris.size > 1) toast("فعلاً فقط فایل اول انتخاب شد.")
                }
            }
        }
    }

    private fun setSelected(uri: Uri) {
        selectedUri = uri
        var name = uri.lastPathSegment ?: "file"
        var size = -1L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) c.getString(nameIdx)?.let { name = it }
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx)
                }
            }
        } catch (e: Exception) {
            // keep fallback name/size
        }
        selectedName = name
        selectedSize = size
        UiState.error = null
        if (UiState.step == 3) UiState.step = 1
    }

    private fun startUpload() {
        val uri = selectedUri ?: return
        UiState.error = null
        val svc = Intent(this, UploadService::class.java).apply {
            action = UploadService.ACTION_UPLOAD
            putExtra(UploadService.EXTRA_URI, uri.toString())
            putExtra(UploadService.EXTRA_NAME, selectedName)
            putExtra(UploadService.EXTRA_SIZE, selectedSize)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startForegroundServiceCompat(svc)
        UiState.step = 2
        UiState.percent = 0
        render()
    }

    private fun confirmDelete(item: HistItem) {
        AlertDialog.Builder(this)
            .setTitle("حذف فایل")
            .setMessage("«${item.name}» همین حالا از سرور حذف بشه؟ لینکش دیگه کار نمی‌کنه.")
            .setPositiveButton("حذف کن") { _, _ ->
                toast("در حال حذف…")
                startServiceAction(UploadService.ACTION_DELETE, item.id)
            }
            .setNegativeButton("انصراف", null)
            .show()
    }

    private fun startServiceAction(action: String, id: String?) {
        val svc = Intent(this, UploadService::class.java).apply {
            this.action = action
            if (id != null) putExtra(DeleteScheduler.EXTRA_ID, id)
        }
        startForegroundServiceCompat(svc)
    }

    private fun startForegroundServiceCompat(intent: Intent) {
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent)
        else startService(intent)
    }

    private fun copyText(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("link", text))
        toast("کپی شد ✅")
    }

    private fun shareText(text: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(send, "ارسال برای AI"))
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 21)
        }
    }
}
