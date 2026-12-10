package com.mcboys.mic

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.*
import android.widget.*
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class BubbleView(context: Context, private val logoResId: Int) : View(context) {
    private val dm = resources.displayMetrics
    private val dp = dm.density
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * dp
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f * dp
        strokeCap = Paint.Cap.ROUND
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF0B1018")
    }
    private val clipPath = Path()
    private val ovalRect = RectF()
    private var logoBmp: Bitmap? = null

    var accentColor: Int = Color.parseColor("#FF4DB8FF")
    var fxOn: Boolean = true
    var muted: Boolean = false
    var inputLevel: Float = 0f

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        contentDescription = "TRP floating controller bubble. Tap for controls, drag to move or drop on X to stop."
        logoBmp = decodeLogo()
    }

    private fun decodeLogo(): Bitmap? {
        return try {
            val d = context.getDrawable(logoResId) ?: return null
            if (d is BitmapDrawable && d.bitmap != null) return d.bitmap
            val size = (64 * dp).roundToInt().coerceAtLeast(64)
            val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            d.setBounds(0, 0, size, size)
            d.draw(c)
            b
        } catch (_: Throwable) {
            null
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val pad = 4f * dp
        val cx = w * 0.5f
        val cy = h * 0.5f
        val r = (min(w, h) * 0.5f) - pad

        val stateColor = when {
            muted -> Color.parseColor("#FFFF3B30")
            fxOn -> accentColor
            else -> Color.parseColor("#FF64748B")
        }

        ringPaint.color = stateColor
        ringPaint.setShadowLayer(5f * dp, 0f, 0f, stateColor)
        canvas.drawCircle(cx, cy, r, bgPaint)

        logoBmp?.let { bmp ->
            canvas.save()
            clipPath.reset()
            clipPath.addCircle(cx, cy, (r - 1.5f * dp).coerceAtLeast(4f), Path.Direction.CW)
            canvas.clipPath(clipPath)
            val dst = RectF(cx - r, cy - r, cx + r, cy + r)
            canvas.drawBitmap(bmp, null, dst, null)
            canvas.restore()
        }

        canvas.drawCircle(cx, cy, r, ringPaint)

        if (fxOn && !muted && inputLevel > 0.01f) {
            arcPaint.color = accentColor
            ovalRect.set(cx - r, cy - r, cx + r, cy + r)
            val sweep = (inputLevel.coerceIn(0f, 1f) * 320f).coerceAtLeast(16f)
            canvas.drawArc(ovalRect, -90f, sweep, false, arcPaint)
        }
    }
}

class DropDismissView(context: Context) : View(context) {
    private val dp = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * dp
        color = Color.parseColor("#FFFF5C5C")
    }
    private val xPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 2.6f * dp
        strokeCap = Paint.Cap.ROUND
    }
    var highlighted: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    init {
        contentDescription = "Drop here to stop floating controller"
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = min(cx, cy) - 4f * dp
        fillPaint.color = if (highlighted) Color.parseColor("#E6FF3B30") else Color.parseColor("#B31A0B0E")
        canvas.drawCircle(cx, cy, r, fillPaint)
        canvas.drawCircle(cx, cy, r, strokePaint)
        val arm = r * 0.34f
        canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, xPaint)
        canvas.drawLine(cx - arm, cy + arm, cx + arm, cy - arm, xPaint)
    }
}

class GlowSeekBar(context: Context, var onChanged: (Int, Boolean) -> Unit) : View(context) {
    private val dp = resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#33FFFFFF")
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF0B1018") }
    private val bubbleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFEAF2FF")
        textSize = 12f * dp
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    var progressVal: Int = 78
        set(value) {
            field = value.coerceIn(0, 100)
            invalidate()
        }
    var accentColor: Int = Color.parseColor("#FF4DB8FF")
    private var dragging = false
    private var lastDetent = -1

    init {
        contentDescription = "Badness level slider from 0 to 100 percent"
        isClickable = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (48 * dp).roundToInt()
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val padX = 14f * dp
        val trackW = (width - padX * 2f).coerceAtLeast(10f)
        val cy = height * 0.56f
        val barH = 8f * dp
        val frac = progressVal / 100f
        val thumbX = padX + trackW * frac

        canvas.drawRoundRect(padX, cy - barH * 0.5f, padX + trackW, cy + barH * 0.5f, barH, barH, trackPaint)
        fillPaint.color = accentColor
        canvas.drawRoundRect(padX, cy - barH * 0.5f, thumbX, cy + barH * 0.5f, barH, barH, fillPaint)

        thumbPaint.setShadowLayer(4f * dp, 0f, 0f, accentColor)
        canvas.drawCircle(thumbX, cy, 10.5f * dp, thumbPaint)

        if (dragging) {
            val bw = 42f * dp
            val bh = 20f * dp
            val bx = thumbX.coerceIn(bw * 0.5f + 2f, width - bw * 0.5f - 2f)
            canvas.drawRoundRect(bx - bw * 0.5f, 2f * dp, bx + bw * 0.5f, 2f * dp + bh, 8f * dp, 8f * dp, bubblePaint)
            canvas.drawText("$progressVal%", bx, 16f * dp, bubbleTextPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val padX = 14f * dp
        val trackW = (width - padX * 2f).coerceAtLeast(10f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = event.actionMasked != MotionEvent.ACTION_UP
                val pct = (((event.x - padX) / trackW) * 100f).roundToInt().coerceIn(0, 100)
                val detent = pct / 10
                if (detent != lastDetent) {
                    lastDetent = detent
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                if (pct != progressVal) {
                    progressVal = pct
                    onChanged(pct, true)
                } else {
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                invalidate()
                onChanged(progressVal, false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

class OverlayPanelView(
    context: Context,
    private val onClose: () -> Unit,
    private val onBadness: (Int) -> Unit,
    private val onPreset: (Int) -> Unit,
    private val onToggleFx: () -> Unit,
    private val onToggleMute: () -> Unit,
    private val onOpenApp: () -> Unit,
    private val onHideBubble: () -> Unit,
) : FrameLayout(context) {

    private val dp = resources.displayMetrics.density
    private val cardRoot: LinearLayout
    private val avatarView: ImageView
    private val userView: TextView
    private val ledView: View
    private val badnessText: TextView
    private val seekBar: GlowSeekBar
    private val fxBtn: Button
    private val muteBtn: Button
    private val inMeterFill: View
    private val outMeterFill: View
    private val presetBtns = mutableListOf<Button>()

    private var accentColor = Color.parseColor("#FF4DB8FF")
    private var lastAvatarKey = ""

    private fun dpInt(v: Int) = (v * dp).roundToInt()

    private fun roundedBg(fill: Int, stroke: Int = 0, radiusDp: Int = 14): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * dp
            setColor(fill)
            if (stroke != 0) setStroke(max(1, (1f * dp).roundToInt()), stroke)
        }

    init {
        cardRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(14), dpInt(12), dpInt(14), dpInt(14))
            background = roundedBg(Color.parseColor("#EB0B1018"), Color.parseColor("#33FFFFFF"), 24)
            clipToPadding = false
        }

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(cardRoot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 1. Header Row
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        avatarView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) = o.setOval(0, 0, v.width, v.height)
            }
            contentDescription = "Profile avatar"
        }
        header.addView(avatarView, LinearLayout.LayoutParams(dpInt(36), dpInt(36)))

        val nameCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(10), 0, dpInt(6), 0)
        }
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ledView = View(context).apply {
            background = roundedBg(Color.parseColor("#FF22C55E"), 0, 99)
        }
        titleRow.addView(ledView, LinearLayout.LayoutParams(dpInt(9), dpInt(9)).apply { rightMargin = dpInt(6) })
        userView = TextView(context).apply {
            text = "TRP"
            setTextColor(Color.parseColor("#FFEAF2FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleRow.addView(userView)
        nameCol.addView(titleRow)
        nameCol.addView(TextView(context).apply {
            text = "✦·₊ 𝑻𝑹𝑷"
            setTextColor(Color.parseColor("#FF9FB2C8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        header.addView(nameCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        val closeBtn = Button(context).apply {
            text = "✕"
            setTextColor(Color.parseColor("#FFEAF2FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = roundedBg(Color.parseColor("#24FFFFFF"), Color.parseColor("#33FFFFFF"), 99)
            setPadding(0, 0, 0, 0)
            contentDescription = "Close overlay panel"
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onClose()
            }
        }
        header.addView(closeBtn, LinearLayout.LayoutParams(dpInt(48), dpInt(48)))
        cardRoot.addView(header)

        // 2. Badness Header + Thick Slider
        val badRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dpInt(10), 0, dpInt(2))
        }
        badRow.addView(TextView(context).apply {
            text = "BADNESS"
            setTextColor(Color.parseColor("#FF9FB2C8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        badnessText = TextView(context).apply {
            text = "78%"
            setTextColor(Color.parseColor("#FFEAF2FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
        }
        badRow.addView(badnessText)
        cardRoot.addView(badRow)

        seekBar = GlowSeekBar(context) { v, _ ->
            badnessText.text = "$v%"
            onBadness(v)
        }
        cardRoot.addView(seekBar, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(48)))

        // 3. 3x2 Full-Name Preset Grid
        val names = McBoysBridge.cachedPresetNames
        var idx = 0
        for (rowIdx in 0 until 2) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dpInt(4), 0, 0)
            }
            for (colIdx in 0 until 3) {
                val pIdx = idx++
                val label = names.getOrNull(pIdx) ?: "Preset $pIdx"
                val btn = Button(context).apply {
                    text = label
                    isAllCaps = false
                    setTextColor(Color.parseColor("#FFEAF2FF"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 2
                    minHeight = dpInt(48)
                    setPadding(dpInt(4), dpInt(4), dpInt(4), dpInt(4))
                    background = roundedBg(Color.parseColor("#182235"), Color.parseColor("#33FFFFFF"), 12)
                    contentDescription = "Apply $label preset"
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onPreset(pIdx)
                    }
                }
                presetBtns += btn
                val lp = LinearLayout.LayoutParams(0, dpInt(48), 1f).apply {
                    if (colIdx < 2) rightMargin = dpInt(6)
                }
                row.addView(btn, lp)
            }
            cardRoot.addView(row)
        }

        // 4. FX ON/OFF & PANIC MUTE (56dp)
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dpInt(10), 0, dpInt(8))
        }
        fxBtn = Button(context).apply {
            text = "FX ON"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            contentDescription = "Toggle effects on or off"
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onToggleFx()
            }
        }
        muteBtn = Button(context).apply {
            text = "PANIC MUTE"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            contentDescription = "Toggle panic mute"
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onToggleMute()
            }
        }
        btnRow.addView(fxBtn, LinearLayout.LayoutParams(0, dpInt(56), 1f).apply { rightMargin = dpInt(8) })
        btnRow.addView(muteBtn, LinearLayout.LayoutParams(0, dpInt(56), 1f))
        cardRoot.addView(btnRow)

        // 5. Dual Input/Output Meters
        val meterPair = makeMeterPair()
        inMeterFill = meterPair.first
        outMeterFill = meterPair.second

        // 6. Footer Row (>=48dp)
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dpInt(10), 0, 0)
        }
        val openBtn = Button(context).apply {
            text = "Open App"
            isAllCaps = false
            setTextColor(Color.parseColor("#FF050810"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(Color.WHITE, 0, 12)
            contentDescription = "Open full app"
            setOnClickListener { onOpenApp() }
        }
        val hideBtn = Button(context).apply {
            text = "Hide Bubble"
            isAllCaps = false
            setTextColor(Color.parseColor("#FFEAF2FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(Color.parseColor("#18FFFFFF"), Color.parseColor("#33FFFFFF"), 12)
            contentDescription = "Hide floating bubble"
            setOnClickListener { onHideBubble() }
        }
        footer.addView(openBtn, LinearLayout.LayoutParams(0, dpInt(48), 1f).apply { rightMargin = dpInt(8) })
        footer.addView(hideBtn, LinearLayout.LayoutParams(0, dpInt(48), 1f))
        cardRoot.addView(footer)
    }

    private fun makeMeterPair(): Pair<View, View> {
        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        fun addBar(label: String): View {
            box.addView(TextView(context).apply {
                text = label
                setTextColor(Color.parseColor("#FF9FB2C8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dpInt(4), 0, dpInt(2))
            })
            val track = FrameLayout(context).apply {
                background = roundedBg(Color.parseColor("#22FFFFFF"), 0, 4)
            }
            val fill = View(context).apply {
                background = roundedBg(accentColor, 0, 4)
                pivotX = 0f
                scaleX = 0.02f
            }
            track.addView(fill, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            box.addView(track, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(6)))
            return fill
        }
        val inf = addBar("INPUT")
        val outf = addBar("OUTPUT")
        cardRoot.addView(box)
        return Pair(inf, outf)
    }

    fun applyState(
        username: String,
        avatarUrl: String,
        accentHex: String,
        badness: Int,
        activePresetIdx: Int,
        fxOn: Boolean,
        muted: Boolean,
        isLive: Boolean
    ) {
        accentColor = try {
            Color.parseColor(accentHex)
        } catch (_: Throwable) {
            Color.parseColor("#FF4DB8FF")
        }
        userView.text = username.ifBlank { "TRP" }
        cardRoot.background = roundedBg(Color.parseColor("#EB0B1018"), (accentColor and 0x00FFFFFF) or 0x55000000, 24)

        val ledColor = when {
            muted -> Color.parseColor("#FFFF3B30")
            isLive && fxOn -> Color.parseColor("#FF22C55E")
            fxOn -> accentColor
            else -> Color.parseColor("#FF64748B")
        }
        ledView.background = roundedBg(ledColor, 0, 99)

        if (avatarUrl != lastAvatarKey) {
            lastAvatarKey = avatarUrl
            updateAvatar(avatarUrl)
        }

        seekBar.accentColor = accentColor
        seekBar.progressVal = badness
        badnessText.text = "$badness%"

        val names = McBoysBridge.cachedPresetNames
        presetBtns.forEachIndexed { idx, btn ->
            btn.text = names.getOrNull(idx) ?: "Preset $idx"
            val active = idx == activePresetIdx
            btn.background = if (active) {
                roundedBg(accentColor, Color.WHITE, 12)
            } else {
                roundedBg(Color.parseColor("#182235"), Color.parseColor("#33FFFFFF"), 12)
            }
            btn.setTextColor(if (active) Color.parseColor("#FF050810") else Color.parseColor("#FFEAF2FF"))
        }

        fxBtn.text = if (fxOn) "FX ON" else "FX OFF"
        fxBtn.background = if (fxOn) roundedBg(accentColor, Color.WHITE, 14) else roundedBg(Color.parseColor("#242C3D"), Color.parseColor("#33FFFFFF"), 14)
        fxBtn.setTextColor(if (fxOn) Color.parseColor("#FF050810") else Color.parseColor("#FFEAF2FF"))

        muteBtn.text = if (muted) "UNMUTE" else "PANIC MUTE"
        muteBtn.background = if (muted) roundedBg(Color.parseColor("#FFFF3B30"), Color.WHITE, 14) else roundedBg(Color.parseColor("#44FF3B30"), Color.parseColor("#FFFF453A"), 14)
        muteBtn.setTextColor(Color.WHITE)
    }

    fun updateMeters(inPeak: Float, outPeak: Float) {
        inMeterFill.scaleX = inPeak.coerceIn(0.02f, 1f)
        outMeterFill.scaleX = (outPeak * 0.35f).coerceIn(0.02f, 1f)
        val clip = outPeak >= 0.985f
        inMeterFill.background = roundedBg(accentColor, 0, 4)
        outMeterFill.background = roundedBg(if (clip) Color.parseColor("#FFFF3B30") else accentColor, 0, 4)
    }

    private fun updateAvatar(src: String) {
        if (src.startsWith("data:image")) {
            val comma = src.indexOf(',')
            if (comma > 0) {
                try {
                    val bytes = Base64.decode(src.substring(comma + 1), Base64.DEFAULT)
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bmp != null) {
                        avatarView.setImageBitmap(bmp)
                        return
                    }
                } catch (_: Throwable) {}
            }
        }
        val logoId = context.resources.getIdentifier("trp_bubble_logo", "drawable", context.packageName)
        avatarView.setImageResource(if (logoId != 0) logoId else context.applicationInfo.icon)
    }
}
