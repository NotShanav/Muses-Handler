package com.muses.handler

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

data class RemoteSong(val index: Int, val id: String, val title: String, val artist: String)

private val PAGE = Color.rgb(22, 18, 30)
private val SHEET = Color.rgb(34, 29, 45)
private val ACCENT = Color.rgb(176, 148, 255)
private val SOFT = Color.rgb(165, 158, 180)

private fun Context.dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

private fun Context.label(size: Float, color: Int = Color.WHITE) = TextView(this).apply {
    textSize = size; setTextColor(color); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
}

private fun rounded(color: Int, radius: Float) = GradientDrawable().apply { setColor(color); cornerRadius = radius }

/** Play, pause, previous and next drawn as shapes, so no phone turns them into emoji. */
@SuppressLint("ViewConstructor")
private class IconButton(context: Context, var kind: String, private val filled: Boolean) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (filled) { paint.color = Color.WHITE; canvas.drawCircle(w / 2, h / 2, w / 2, paint) }
        paint.color = if (filled) PAGE else Color.WHITE
        val s = w * if (filled) 0.17f else 0.24f
        canvas.save()
        canvas.translate(w / 2, h / 2)
        fun triangle(from: Float, to: Float) {
            path.reset(); path.moveTo(from, -s); path.lineTo(to, 0f); path.lineTo(from, s); path.close()
            canvas.drawPath(path, paint)
        }
        when (kind) {
            "play" -> triangle(-s * 0.7f, s)
            "pause" -> { canvas.drawRect(-s * 0.8f, -s, -s * 0.25f, s, paint); canvas.drawRect(s * 0.25f, -s, s * 0.8f, s, paint) }
            "next" -> { triangle(-s, s * 0.6f); canvas.drawRect(s * 0.6f, -s, s, s, paint) }
            "previous" -> { triangle(s, -s * 0.6f); canvas.drawRect(-s, -s, -s * 0.6f, s, paint) }
        }
        canvas.restore()
    }
}

/** Now playing, with "Up next" as a sheet that is tapped or dragged up over a shrinking page. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class RemoteScreen(context: Context, private val actions: Actions) : FrameLayout(context) {
    interface Actions {
        fun transport(action: String)
        fun continueOnLaptop()
        fun jump(song: RemoteSong)
        fun remove(song: RemoteSong)
        fun move(song: RemoteSong, to: Int)
    }

    var touchingQueue = false
        private set

    private val rowHeight = context.dp(64)
    private val peek = context.dp(76)
    private val topGap = context.dp(56)

    private val cover = context.label(72f).apply { gravity = Gravity.CENTER }
    private val title = context.label(22f).apply { gravity = Gravity.CENTER }
    private val artist = context.label(15f, SOFT).apply { gravity = Gravity.CENTER }
    private val toggle = IconButton(context, "play", true)
    private val upNext = context.label(16f).apply { gravity = Gravity.CENTER }
    private val rows = FrameLayout(context)
    private val scroll = ScrollView(context).apply { addView(rows); isVerticalScrollBarEnabled = false }
    private val page = page()
    private val sheet = Sheet()
    private var songs = listOf<RemoteSong>()
    private var nowIndex = 0

    init {
        setBackgroundColor(Color.BLACK)
        addView(page, LayoutParams(-1, -1))
        addView(sheet, LayoutParams(-1, -1).apply { topMargin = topGap })
    }

    private fun page() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(context.dp(28), context.dp(24), context.dp(28), peek + context.dp(8))
        setBackgroundColor(PAGE)
        clipToOutline = true
        addView(context.label(12f, SOFT).apply { text = "PLAYING ON YOUR LAPTOP"; gravity = Gravity.CENTER })
        cover.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR, intArrayOf(ACCENT, Color.rgb(84, 52, 140)),
        ).apply { cornerRadius = context.dp(24).toFloat() }
        // The cover takes whatever height is left, so short screens do not push the controls off.
        val holder = object : FrameLayout(context) {
            override fun onMeasure(w: Int, h: Int) {
                val side = minOf(MeasureSpec.getSize(w), MeasureSpec.getSize(h))
                cover.layoutParams = LayoutParams(side, side, Gravity.CENTER)
                super.onMeasure(w, h)
            }
        }
        holder.addView(cover)
        addView(holder, LinearLayout.LayoutParams(-1, 0, 1f).apply { setMargins(0, context.dp(20), 0, context.dp(20)) })
        addView(title, -1, -2)
        addView(artist, -1, -2)
        val controls = LinearLayout(context).apply { gravity = Gravity.CENTER }
        fun add(button: IconButton, size: Int, description: String, action: String) {
            button.contentDescription = description
            button.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                actions.transport(action)
            }
            controls.addView(button, LinearLayout.LayoutParams(context.dp(size), context.dp(size)).apply { setMargins(context.dp(18), 0, context.dp(18), 0) })
        }
        add(IconButton(context, "previous", false), 56, "Previous", "previous")
        add(toggle, 76, "Play or pause", "toggle")
        add(IconButton(context, "next", false), 56, "Next", "next")
        addView(controls, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, context.dp(20), 0, context.dp(12)) })
        addView(context.label(14f, ACCENT).apply {
            text = "Continue phone's song on laptop"
            gravity = Gravity.CENTER
            setPadding(0, context.dp(12), 0, context.dp(12))
            setOnClickListener { actions.continueOnLaptop() }
        }, -1, -2)
    }

    fun playing(playing: Boolean) {
        toggle.kind = if (playing) "pause" else "play"
        toggle.invalidate()
    }

    fun message(text: String) {
        artist.maxLines = 3
        artist.text = text
    }

    fun queue(queue: List<RemoteSong>) {
        val now = queue.firstOrNull()
        nowIndex = now?.index ?: 0
        title.text = now?.title ?: "Nothing in the queue"
        artist.maxLines = 1
        artist.text = now?.artist.orEmpty()
        cover.text = now?.title?.trim()?.take(1)?.uppercase().orEmpty()
        songs = queue.drop(1)
        build()
    }

    fun closeQueue(): Boolean {
        if (!sheet.open) return false
        sheet.settle(false)
        return true
    }

    private fun build() {
        upNext.text = if (songs.isEmpty()) "Queue is empty" else "Up next · ${songs.first().title}"
        rows.removeAllViews()
        rows.minimumHeight = songs.size * rowHeight
        songs.forEachIndexed { n, song ->
            rows.addView(Row(song), LayoutParams(-1, rowHeight).apply { topMargin = n * rowHeight })
        }
    }

    /** Shows an edit at once; the laptop's next picture confirms it or puts it back. */
    private fun edit(change: MutableList<RemoteSong>.() -> Unit) {
        songs = songs.toMutableList().apply(change).mapIndexed { n, s -> s.copy(index = nowIndex + 1 + n) }
        build()
    }

    /** Swipe left removes, swipe right plays next, the grip on the right drags to reorder. */
    private inner class Row(private val song: RemoteSong) : FrameLayout(context) {
        private val hint = context.label(14f).apply { setPadding(context.dp(24), 0, context.dp(24), 0) }
        private val front = LinearLayout(context)
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var swiping = false
        private var armed = false
        private var speed: VelocityTracker? = null

        init {
            addView(hint, LayoutParams(-1, -1))
            front.setBackgroundColor(SHEET)
            front.gravity = Gravity.CENTER_VERTICAL
            val names = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(24), 0, context.dp(8), 0)
                addView(context.label(16f).apply { text = song.title })
                addView(context.label(13f, SOFT).apply { text = song.artist })
            }
            front.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
            val grip = context.label(22f, SOFT).apply { text = "≡"; gravity = Gravity.CENTER; contentDescription = "Drag to reorder" }
            front.addView(grip, context.dp(64), -1)
            front.setOnClickListener { actions.jump(song); sheet.settle(false) }
            grip.setOnTouchListener(Reorder())
            addView(front, LayoutParams(-1, -1))
        }

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; swiping = false; touchingQueue = true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = abs(e.rawX - downX)
                    if (!swiping && dx > slop && dx > abs(e.rawY - downY) * 1.5f) {
                        swiping = true
                        parent.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touchingQueue = false
            }
            return swiping
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val dx = e.rawX - downX
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    (speed ?: VelocityTracker.obtain().also { speed = it }).addMovement(e)
                    front.translationX = dx
                    hint.setBackgroundColor(if (dx < 0) Color.rgb(176, 48, 72) else Color.rgb(48, 130, 92))
                    hint.text = if (dx < 0) "Remove" else "Play next"
                    hint.gravity = Gravity.CENTER_VERTICAL or if (dx < 0) Gravity.END else Gravity.START
                    val past = abs(dx) > width * 0.35f
                    if (past && !armed) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    armed = past
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val flick = speed?.run { computeCurrentVelocity(1000); xVelocity } ?: 0f
                    speed?.recycle(); speed = null
                    val commit = e.actionMasked == MotionEvent.ACTION_UP &&
                        (armed || (abs(flick) > context.dp(900) && flick * dx > 0))
                    armed = false
                    if (!commit) {
                        front.animate().translationX(0f).setDuration(180).start()
                        touchingQueue = false
                    } else {
                        front.animate().translationX(if (dx < 0) -width.toFloat() else width.toFloat()).setDuration(160).withEndAction {
                            touchingQueue = false
                            if (dx < 0) {
                                actions.remove(song)
                                edit { removeAll { it.index == song.index } }
                            } else {
                                actions.move(song, nowIndex + 1)
                                edit { val at = indexOfFirst { it.index == song.index }; if (at >= 0) add(0, removeAt(at)) }
                            }
                        }.start()
                    }
                }
            }
            return true
        }

        private inner class Reorder : OnTouchListener {
            private var startY = 0f
            private var startScroll = 0
            private var from = 0
            private var to = 0

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.parent.requestDisallowInterceptTouchEvent(true)
                        touchingQueue = true
                        startY = e.rawY; startScroll = scroll.scrollY
                        from = songs.indexOfFirst { it.index == song.index }; to = from
                        this@Row.translationZ = context.dp(8).toFloat()
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        // Near either edge the list creeps along with the finger.
                        val here = IntArray(2).also { scroll.getLocationOnScreen(it) }
                        if (e.rawY < here[1] + rowHeight) scroll.scrollBy(0, -context.dp(10))
                        if (e.rawY > here[1] + scroll.height - rowHeight) scroll.scrollBy(0, context.dp(10))
                        val dy = e.rawY - startY + (scroll.scrollY - startScroll)
                        this@Row.translationY = dy.coerceIn(-from * rowHeight.toFloat(), (songs.size - 1 - from) * rowHeight.toFloat())
                        val target = (from + (this@Row.translationY / rowHeight).roundToInt()).coerceIn(0, songs.size - 1)
                        if (target != to) {
                            to = target
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            for (n in 0 until rows.childCount) {
                                if (n == from) continue
                                val shift = when (n) {
                                    in (from + 1)..to -> -rowHeight
                                    in to until from -> rowHeight
                                    else -> 0
                                }
                                rows.getChildAt(n).animate().translationY(shift.toFloat()).setDuration(140).start()
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        touchingQueue = false
                        val moved = e.actionMasked == MotionEvent.ACTION_UP && to != from
                        if (moved) {
                            actions.move(song, nowIndex + 1 + to)
                            edit { add(to, removeAt(from)) }
                        } else {
                            build()
                        }
                    }
                }
                return true
            }
        }
    }

    private inner class Sheet : LinearLayout(context) {
        var open = false
            private set
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private val header = LinearLayout(context)
        private var downY = 0f
        private var downX = 0f
        private var startShift = 0f
        private var speed: VelocityTracker? = null
        private var animator: ValueAnimator? = null
        private val closedShift get() = (height - peek).toFloat().coerceAtLeast(0f)

        init {
            orientation = VERTICAL
            val r = context.dp(24).toFloat()
            background = GradientDrawable().apply { setColor(SHEET); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
            header.orientation = VERTICAL
            header.gravity = Gravity.CENTER_HORIZONTAL
            header.setPadding(context.dp(24), context.dp(10), context.dp(24), 0)
            header.addView(View(context).apply { background = rounded(SOFT, context.dp(2).toFloat()) }, context.dp(36), context.dp(4))
            header.addView(upNext, LayoutParams(-1, -2).apply { topMargin = context.dp(14) })
            header.setOnClickListener { settle(!open) }
            addView(header, -1, peek)
            addView(scroll, LayoutParams(-1, 0, 1f))
        }

        override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
            super.onSizeChanged(w, h, oldW, oldH)
            post { if (animator?.isRunning != true) shift(if (open) 0f else closedShift) }
        }

        private fun shift(y: Float) {
            translationY = y
            val p = if (closedShift > 0f) 1f - y / closedShift else 0f
            val scale = 1f - 0.08f * p
            page.scaleX = scale
            page.scaleY = scale
            page.alpha = 1f - 0.5f * p
            page.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) =
                    outline.setRoundRect(0, 0, view.width, view.height, context.dp(28) * p)
            }
        }

        fun settle(toOpen: Boolean) {
            open = toOpen
            animator?.cancel()
            animator = ValueAnimator.ofFloat(translationY, if (toOpen) 0f else closedShift).apply {
                duration = 300
                interpolator = DecelerateInterpolator(1.8f)
                addUpdateListener { shift(it.animatedValue as Float) }
                start()
            }
        }

        private fun start(e: MotionEvent) {
            animator?.cancel()
            downX = e.rawX; downY = e.rawY; startShift = translationY
        }

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) start(e)
            if (e.actionMasked != MotionEvent.ACTION_MOVE) return false
            val dy = e.rawY - downY
            if (abs(dy) <= slop || abs(dy) <= abs(e.rawX - downX)) return false
            // Open, the list scrolls; only a pull down from its very top moves the sheet.
            return !open || e.y < peek || (dy > 0 && scroll.scrollY == 0)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val velocity = speed ?: VelocityTracker.obtain().also { speed = it }
            // Tracked in screen space, because the sheet moves under the finger.
            MotionEvent.obtain(e).apply { setLocation(e.rawX, e.rawY); velocity.addMovement(this); recycle() }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> start(e)
                MotionEvent.ACTION_MOVE -> shift((startShift + e.rawY - downY).coerceIn(0f, closedShift))
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    velocity.computeCurrentVelocity(1000)
                    val v = velocity.yVelocity
                    velocity.recycle(); speed = null
                    if (abs(e.rawY - downY) <= slop && e.actionMasked == MotionEvent.ACTION_UP) settle(!open)
                    else settle(if (abs(v) > context.dp(500)) v < 0 else translationY < closedShift / 2)
                }
            }
            return true
        }
    }
}
