package net.asklab.caption

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.view.updateLayoutParams
import androidx.core.view.updateMargins

object CaptionBarUtils {
    private const val TITLE_TEXT_SP = 18f
    private const val TITLE_TEXT_MIN_SP = 10f

    data class CaptionGeometry(
        val captionBottomPx: Int,
        val contentTopPx: Int?,
        val source: String,
    ) {
        val topChromePx: Int get() = maxOf(captionBottomPx, contentTopPx ?: 0)

        fun additionalPaddingPx(workspaceTopPx: Int, basePaddingTopPx: Int): Int =
            (captionBottomPx - workspaceTopPx - basePaddingTopPx).coerceAtLeast(0)
    }

    /** Coordinates are relative to decor, not the view's immediate parent or the display. */
    @JvmStatic
    fun topInDecor(decor: ViewGroup, view: View): Int? = boundsInDecor(decor, view)?.top

    private fun boundsInDecor(decor: ViewGroup, view: View): Rect? {
        if (!ViewCompat.isLaidOut(decor) || !ViewCompat.isLaidOut(view)) return null
        var parent: View? = view
        while (parent !== decor) {
            parent = parent?.parent as? View ?: return null
        }
        val bounds = Rect(0, 0, view.width, view.height)
        decor.offsetDescendantRectToMyCoords(view, bounds)
        return bounds
    }

    private fun nativeCaption(decor: ViewGroup): View? {
        val captionId = decor.resources.getIdentifier("caption", "id", "android")
        return if (captionId != 0) decor.findViewById(captionId) else null
    }

    enum class CaptionHost { NATIVE_DECOR, INSETS, UNRESOLVED }

    /** Ownership is independent of visibility: a hidden native caption still belongs to decor. */
    @JvmStatic
    @JvmOverloads
    fun captionHost(
        window: Window,
        insets: WindowInsetsCompat? = ViewCompat.getRootWindowInsets(window.decorView),
    ): CaptionHost {
        val decor = window.decorView as ViewGroup
        if (nativeCaption(decor) != null) return CaptionHost.NATIVE_DECOR
        // A laid-out, attached decor without a native caption uses the surface/insets path,
        // including fullscreen windows with zero caption insets.
        if (ViewCompat.isLaidOut(decor) && decor.width > 0 && decor.height > 0 && insets != null) {
            return CaptionHost.INSETS
        }
        return CaptionHost.UNRESOLVED
    }

    /** Fallback for decor captions that do not publish WindowInsets control rectangles. */
    @JvmStatic
    fun measureNativeCaptionControls(window: Window): List<Rect> {
        val decor = window.decorView as ViewGroup
        val caption = nativeCaption(decor) ?: return emptyList()
        if (generateSequence(caption as View?) { it.parent as? View }
                .any { it.visibility != View.VISIBLE }) return emptyList()
        val captionBounds = boundsInDecor(decor, caption) ?: return emptyList()
        val controls = mutableListOf<Rect>()
        fun visit(view: View) {
            if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return
            val before = controls.size
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
            // Prefer actual buttons over a clickable container spanning the entire caption.
            if (view !== caption && view.isClickable && controls.size == before) {
                boundsInDecor(decor, view)?.let { bounds ->
                    if (bounds.intersect(captionBounds) && !bounds.isEmpty) controls.add(bounds)
                }
            }
        }
        visit(caption)
        return controls
    }

    @JvmStatic
    @JvmOverloads
    fun measureCaption(
        window: Window,
        insets: WindowInsetsCompat? = ViewCompat.getRootWindowInsets(window.decorView),
    ): CaptionGeometry {
        val decor = window.decorView as ViewGroup
        val contentTop = decor.findViewById<View>(android.R.id.content)?.let { topInDecor(decor, it) }
        val insetBottom = maxOf(
            insets?.getInsets(WindowInsetsCompat.Type.captionBar())?.top ?: 0,
            insets?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0,
            insets?.let { boundingRects(it).maxOfOrNull { rect -> rect.bottom } } ?: 0,
        )
        // Older decor implementations reserve caption space without publishing caption insets.
        val nativeBottom = nativeCaption(decor)?.takeIf { caption ->
            caption.height > 0 && generateSequence(caption as View?) { it.parent as? View }
                .all { it.visibility == View.VISIBLE }
        }
            ?.let { caption -> topInDecor(decor, caption)?.plus(caption.height) } ?: 0
        val bottom = maxOf(insetBottom, nativeBottom)
        return when {
            bottom > 0 -> CaptionGeometry(bottom, contentTop,
                if (insetBottom >= nativeBottom) "insets" else "native-caption")
            (contentTop ?: 0) > 0 -> CaptionGeometry(contentTop!!, contentTop, "content-offset")
            else -> CaptionGeometry(0, contentTop, "unmeasured")
        }
    }

    data class CaptionDebug(
        val captionTop: Int,
        val statusTop: Int,
        val captionHeightPx: Int,
        val captionRects: List<Rect>,
        val drawableStartPx: Int,
        val drawableEndPx: Int,
        val headerWidthPx: Int,
        val geometry: CaptionGeometry,
    )

    class CaptionBarBinding internal constructor(
        private val header: ViewGroup,
        private val titleView: TextView,
        private val iconView: ImageView,
        private val actionButton: CaptionActionButton?,
        private val activeTextColor: Int,
        private val inactiveTextColor: Int,
        private val maxTitleLines: Int,
    ) {
        private val debugListeners = mutableListOf<(CaptionDebug) -> Unit>()
        private var lastActionExclusionRect: Rect? = null
        private var titleArea: Rect? = null
        internal fun dispatch(debug: CaptionDebug) {
            debugListeners.forEach { it(debug) }
        }
        fun addDebugListener(listener: (CaptionDebug) -> Unit) {
            debugListeners.add(listener)
        }

        fun setTitle(text: String) {
            titleView.text = text
            titleView.post { adjustTitleTextForCaption(titleView, maxTitleLines) }
        }

        fun setIcon(icon: Drawable?) {
            iconView.setImageDrawable(icon)
            titleArea?.let { layoutTitleAndIcon(it) }
        }

        internal fun layoutTitleAndIcon(area: Rect) {
            titleArea = Rect(area)
            val iconSizePx = minOf(dpToPx(header, 24f), area.height()).coerceAtLeast(0)
            val iconPaddingPx = dpToPx(header, 6f)
            val showIcon = iconView.drawable != null && iconSizePx > 0 &&
                area.width() >= iconPaddingPx + iconSizePx + dpToPx(header, 48f)
            val iconSlotPx = if (showIcon) iconPaddingPx + iconSizePx else 0
            iconView.visibility = if (showIcon) View.VISIBLE else View.GONE
            iconView.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                width = iconSizePx
                height = iconSizePx
                updateMargins(
                    left = area.left + iconPaddingPx,
                    top = area.top + (area.height() - iconSizePx) / 2,
                )
            }
            titleView.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                width = (area.width() - iconSlotPx).coerceAtLeast(0)
                height = area.height().coerceAtLeast(0)
                updateMargins(left = area.left + iconSlotPx, top = area.top)
            }
        }

        fun setActionClickListener(listener: ((View) -> Unit)?) {
            actionButton?.setOnClickListener {
                listener?.invoke(it)
            }
        }

        fun setActive(active: Boolean) {
            val color = if (active) activeTextColor else inactiveTextColor
            titleView.setTextColor(color)
            iconView.alpha = if (active) 1f else 0.45f
            actionButton?.setDotColor(color)
        }

        fun handleActionTouch(event: MotionEvent): Boolean {
            return actionButton?.handleRawTouch(event, lastActionExclusionRect) ?: false
        }

        fun refreshActionTarget() {
            header.post {
                ViewCompat.requestApplyInsets(header)
                updateActionExclusionFromCurrentBounds("refresh")
            }
        }

        internal fun setActionExclusionRect(rect: Rect, reason: String) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
            lastActionExclusionRect = Rect(rect)
            header.systemGestureExclusionRects = listOf(Rect(rect))
            Log.d("CaptionBarUtils", "caption action exclusion=$rect reason=$reason")
        }

        internal fun clearActionExclusionRect() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
            lastActionExclusionRect = null
            header.systemGestureExclusionRects = emptyList()
        }

        private fun updateActionExclusionFromCurrentBounds(reason: String) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
            val button = actionButton ?: return clearActionExclusionRect()
            val rect = if (
                button.visibility == View.VISIBLE &&
                button.isShown &&
                button.width > 0 &&
                button.height > 0
            ) {
                button.touchRectInParent ?: Rect(button.left, button.top, button.right, button.bottom)
            } else {
                lastActionExclusionRect
            }
            if (rect != null && !rect.isEmpty) {
                setActionExclusionRect(rect, reason)
            } else {
                clearActionExclusionRect()
            }
        }
    }

    fun setWindowTitle(
        window: Window,
        titleText: String,
        captionColor: Int? = null,
        useChromeCaptionBackground: Boolean = false,
        placeActionAfterDrawableArea: Boolean = false,
        titleTextColor: Int = 0xFFFFFFFF.toInt(),
        inactiveTitleTextColor: Int = applyAlpha(titleTextColor, 0.45f),
        maxTitleLines: Int = 2,
        actionContentDescription: String? = null,
        onActionClick: ((View) -> Unit)? = null,
        titleIcon: Drawable? = null,
        onTransparentStatus: (String) -> Unit = {},
    ): CaptionBarBinding {
        val decor = window.decorView as ViewGroup
        val context = decor.context
        val header = FrameLayout(context).apply { tag = "caption_bar_container" }
        val iconView = ImageView(context).apply {
            tag = "caption_bar_icon"
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setImageDrawable(titleIcon)
            visibility = View.GONE
        }
        header.addView(iconView, FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.START))
        val titleView = TextView(context).apply {
            setTextColor(titleTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, TITLE_TEXT_SP)
            paint.isFakeBoldText = true
            includeFontPadding = false
            this.maxLines = maxTitleLines.coerceAtLeast(1)
            setHorizontallyScrolling(false)
            setPadding(dpToPx(this, 6f), 0, dpToPx(this, 6f), 0)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
        }
        titleView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                adjustTitleTextForCaption(titleView, maxTitleLines)
            }
        }
        header.addView(
            titleView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.CENTER_VERTICAL,
            ),
        )
        val actionButton = CaptionActionButton(context, titleTextColor).apply {
            visibility = if (onActionClick == null) View.GONE else View.VISIBLE
            contentDescription = actionContentDescription
            setOnClickListener {
                onActionClick?.invoke(it)
            }
        }
        header.addView(
            actionButton,
            FrameLayout.LayoutParams(
                dpToPx(header, 32f),
                dpToPx(header, 40f),
                Gravity.TOP or Gravity.START,
            ),
        )
        WindowCompat.setDecorFitsSystemWindows(window, false)
        decor.post {
            if (header.parent != null) return@post
            runCatching {
                decor.addView(
                    header,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP,
                    ),
                )
                header.bringToFront()
                header.requestApplyInsets()
                Log.d("CaptionBarUtils", "caption visual layer attached to decor")
            }.onFailure { ex ->
                Log.e("CaptionBarUtils", "caption visual layer attach failed", ex)
            }
        }

        val bgColor = when {
            captionColor != null -> captionColor
            useChromeCaptionBackground -> context.getColor(R.color.caption_chrome_bg)
            else -> context.getColor(R.color.caption_default_bg)
        }
        val colors = intArrayOf(bgColor, bgColor)
        val gradient = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, colors)
        header.background = gradient

        val resolvedMaxTitleLines = maxTitleLines.coerceAtLeast(1)
        val binding = CaptionBarBinding(
            header,
            titleView,
            iconView,
            actionButton,
            titleTextColor,
            inactiveTitleTextColor,
            resolvedMaxTitleLines,
        )
        titleView.text = titleText

        val titleBackground = if (useChromeCaptionBackground) {
            null
        } else {
            GradientDrawable().apply {
                setStroke(1, 0x99FFFFFF.toInt())
                captionColor?.let { setColor(it) }
            }
        }

        applyTransparentCaptionBar(
            window,
            window.decorView,
            lightCaptionBackground = ColorUtils.calculateLuminance(bgColor) > 0.5,
        ) { status ->
            onTransparentStatus(status)
        }

        ViewCompat.setOnApplyWindowInsetsListener(header) { _, insets ->
            val headerCaptionRects = boundingRects(insets)
            val sourceInsets = if (headerCaptionRects.isEmpty()) {
                ViewCompat.getRootWindowInsets(decor) ?: insets
            } else {
                insets
            }
            val captionInsets = sourceInsets.getInsets(WindowInsetsCompat.Type.captionBar())
            val statusInsets = sourceInsets.getInsets(WindowInsetsCompat.Type.statusBars())
            val rawCaptionRects = boundingRects(sourceInsets)
            val nativeControlRects = if (rawCaptionRects.isEmpty()) {
                measureNativeCaptionControls(window)
            } else {
                emptyList()
            }
            val useNativeControls = nativeControlRects.isNotEmpty()

            val geometry = measureCaption(window, sourceInsets)
            val captionHeightPx = geometry.captionBottomPx.takeIf { it > 0 } ?: dpToPx(header, 40f)

            // Apply height to header and title.
            header.updateLayoutParams<ViewGroup.LayoutParams> {
                height = captionHeightPx
            }
            titleView.background = titleBackground
            titleView.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                height = captionHeightPx
            }
            val buttonWidthPx = minOf(captionHeightPx, dpToPx(header, 32f))

            header.doOnLayout { v ->
                val headerWidthPx = decor.width.takeIf { it > 0 } ?: v.width
                val captionRects = if (useNativeControls) nativeControlRects else
                    correctStartAndEndRects(rawCaptionRects, headerWidthPx)
                val captionArea = Rect(0, 0, headerWidthPx, captionHeightPx)
                val drawableArea = if (useNativeControls) {
                    findNativeCaptionDrawableArea(captionArea, captionRects)
                } else {
                    findDrawableArea(captionArea, captionRects)
                }
                // Native decor controls live beneath our layer. Keep the whole layer between them,
                // including its background and touch bounds, rather than just narrowing the title.
                val headerLeft = if (useNativeControls) drawableArea.left else 0
                val headerTop = if (useNativeControls) drawableArea.top else 0
                header.updateLayoutParams<FrameLayout.LayoutParams> {
                    width = if (useNativeControls) drawableArea.width() else ViewGroup.LayoutParams.MATCH_PARENT
                    height = if (useNativeControls) drawableArea.height() else captionHeightPx
                    updateMargins(left = headerLeft, top = headerTop)
                }
                val localArea = Rect(drawableArea).apply { offset(-headerLeft, -headerTop) }
                val placeActionAfter = placeActionAfterDrawableArea && !useNativeControls
                val actionWidthPx = if (actionButton.visibility == View.VISIBLE) {
                    if (placeActionAfter) {
                        buttonWidthPx
                    } else {
                        minOf(buttonWidthPx, drawableArea.width()).coerceAtLeast(0)
                    }
                } else {
                    0
                }
                val actionStartPx = if (placeActionAfter && actionWidthPx > 0) {
                    localArea.right
                } else {
                    localArea.right - actionWidthPx
                }
                binding.layoutTitleAndIcon(Rect(localArea.left, localArea.top, actionStartPx, localArea.bottom))
                adjustTitleTextForCaption(titleView, resolvedMaxTitleLines)
                actionButton.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                    width = actionWidthPx
                    height = localArea.height()
                    updateMargins(left = actionStartPx, top = localArea.top)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && actionWidthPx > 0) {
                    val minTouchWidthPx = dpToPx(header, 48f)
                    val extraTouchPx = ((minTouchWidthPx - actionWidthPx).coerceAtLeast(0)) / 2
                    val touchRightLimit = if (placeActionAfter) {
                        headerWidthPx
                    } else {
                        localArea.right
                    }
                    val actionExclusionRect = Rect(
                        (actionStartPx - extraTouchPx).coerceAtLeast(localArea.left),
                        localArea.top,
                        (actionStartPx + actionWidthPx + extraTouchPx).coerceAtMost(touchRightLimit),
                        localArea.bottom,
                    )
                    actionButton.touchRectInParent = Rect(actionExclusionRect)
                    binding.setActionExclusionRect(actionExclusionRect, "layout")
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    actionButton.touchRectInParent = null
                    binding.clearActionExclusionRect()
                }
                binding.dispatch(
                    CaptionDebug(
                        captionTop = captionInsets.top,
                        statusTop = statusInsets.top,
                        captionHeightPx = captionHeightPx,
                        captionRects = captionRects,
                        drawableStartPx = drawableArea.left,
                        drawableEndPx = drawableArea.right,
                        headerWidthPx = headerWidthPx,
                        geometry = geometry,
                    ),
                )
                Log.d(
                    "CaptionBarUtils",
                    "caption layout header=$headerWidthPx drawable=$drawableArea actionStart=${headerLeft + actionStartPx} actionEnd=${headerLeft + actionStartPx + actionWidthPx} actionWidth=$actionWidthPx rects=$captionRects controlsSource=${if (useNativeControls) "native-caption" else "insets"}",
                )
            }

            insets
        }
        var previousGeometry: CaptionGeometry? = null
        var previousControls: List<Rect>? = null
        var previousDecorWidth = -1
        decor.viewTreeObserver.addOnGlobalLayoutListener {
            val geometry = measureCaption(window)
            val controls = if (ViewCompat.getRootWindowInsets(decor)?.let { boundingRects(it) }.orEmpty().isEmpty()) {
                measureNativeCaptionControls(window)
            } else {
                emptyList()
            }
            if (geometry != previousGeometry || controls != previousControls || decor.width != previousDecorWidth) {
                previousGeometry = geometry
                previousControls = controls
                previousDecorWidth = decor.width
                ViewCompat.requestApplyInsets(header)
            }
        }
        if (header.parent != null) {
            header.requestApplyInsets()
        }
        return binding
    }

    private fun adjustTitleTextForCaption(titleView: TextView, maxTitleLines: Int) {
        val availableWidth = titleView.width - titleView.paddingLeft - titleView.paddingRight
        val availableHeight = titleView.height - titleView.paddingTop - titleView.paddingBottom
        if (availableWidth <= 0 || availableHeight <= 0) return

        val text = titleView.text ?: return
        val resolvedMaxLines = maxTitleLines.coerceAtLeast(1)
        titleView.maxLines = resolvedMaxLines
        val defaultPx = spToPx(titleView, TITLE_TEXT_SP)
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_PX, defaultPx)

        val defaultLayout = buildTitleLayout(titleView, text, availableWidth, defaultPx)
        if (defaultLayout.lineCount <= 1) {
            Log.d(
                "CaptionBarUtils",
                "title layout single line width=$availableWidth height=$availableHeight textPx=$defaultPx",
            )
            return
        }

        val minPx = spToPx(titleView, TITLE_TEXT_MIN_SP)
        var low = minPx
        var high = defaultPx
        var best = minPx
        while (low <= high) {
            val mid = (low + high) / 2f
            val layout = buildTitleLayout(titleView, text, availableWidth, mid)
            val candidateHeight = firstLinesHeight(layout, resolvedMaxLines)
            if (candidateHeight <= availableHeight) {
                best = mid
                low = mid + 0.25f
            } else {
                high = mid - 0.25f
            }
        }
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_PX, best)
        titleView.maxLines = resolvedMaxLines
        Log.d(
            "CaptionBarUtils",
            "title layout wrapped lines=${defaultLayout.lineCount} maxLines=$resolvedMaxLines width=$availableWidth height=$availableHeight textPx=$best",
        )
    }

    private fun buildTitleLayout(
        titleView: TextView,
        text: CharSequence,
        widthPx: Int,
        textSizePx: Float,
    ): StaticLayout {
        val paint = TextPaint(titleView.paint).apply {
            textSize = textSizePx
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, widthPx)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(titleView.lineSpacingExtra, titleView.lineSpacingMultiplier)
            .build()
    }

    private fun firstLinesHeight(layout: StaticLayout, maxLines: Int): Int {
        val lineCount = minOf(layout.lineCount, maxLines)
        if (lineCount <= 0) return 0
        return layout.getLineBottom(lineCount - 1) - layout.getLineTop(0)
    }

    /**
     * Make the system caption bar transparent and match its controls to the app-drawn background
     * when supported (Android 15+). Runs after the decor view is ready.
     */
    fun applyTransparentCaptionBar(
        window: Window,
        decorView: View,
        lightCaptionBackground: Boolean = true,
        onResult: (String) -> Unit = {},
    ) {
        decorView.post {
            val controller = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) window.insetsController else null
            val status = if (controller != null) {
                runCatching {
                    val mask = WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND or
                        WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS
                    val appearance = WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND or
                        if (lightCaptionBackground) WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS else 0
                    controller.setSystemBarsAppearance(
                        appearance,
                        mask,
                    )
                    "Transparent caption applied (platform controller, lightBackground=$lightCaptionBackground)"
                }.getOrElse { ex ->
                    "Transparent caption failed: ${ex.javaClass.simpleName}"
                }
            } else {
                "No insets controller; cannot set transparent caption"
            }
            Log.d("CaptionBarUtils", status)
            onResult(status)
        }
    }

    private fun dpToPx(view: View, dp: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, view.resources.displayMetrics).toInt()

    private fun spToPx(view: View, sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, view.resources.displayMetrics)

    /**
     * Compute the widest drawable rect after subtracting stay-away rects from the caption area.
     */
    fun findDrawableArea(captionArea: Rect, captionRects: List<Rect>): Rect {
        if (captionArea.isEmpty) return Rect()
        if (captionRects.isEmpty()) return Rect(captionArea)

        val region = Region(captionArea)
        captionRects.forEach { rect ->
            region.op(rect, Region.Op.DIFFERENCE)
        }
        if (region.isEmpty) return Rect()

        val widest = Rect()
        val iterator = RegionIterator(region)
        val rect = Rect()
        while (iterator.next(rect)) {
            if (rect.width() > widest.width()) {
                widest.set(rect)
            }
        }
        return widest
    }

    private fun findNativeCaptionDrawableArea(captionArea: Rect, controls: List<Rect>): Rect {
        if (captionArea.isEmpty) return Rect()
        val widest = Rect()
        var start = captionArea.left
        fun consider(end: Int) {
            if (end - start > widest.width()) {
                widest.set(start, captionArea.top, end, captionArea.bottom)
            }
        }
        // The whole header needs a clear horizontal span, even when a button is shorter than it.
        controls.filter { Rect.intersects(captionArea, it) }.sortedBy { it.left }.forEach { rect ->
            consider(rect.left.coerceIn(captionArea.left, captionArea.right))
            start = maxOf(start, rect.right.coerceAtMost(captionArea.right))
        }
        consider(captionArea.right)
        return widest
    }

    private fun boundingRects(insets: WindowInsetsCompat): List<Rect> {
        return runCatching {
            val platform = insets.toWindowInsets() ?: return@runCatching emptyList<Rect>()
            val method = platform.javaClass.getMethod("getBoundingRects", Int::class.javaPrimitiveType)
            @Suppress("UNCHECKED_CAST")
            (method.invoke(platform, android.view.WindowInsets.Type.captionBar()) as? List<Rect>).orEmpty()
                .map { Rect(it) }
        }.getOrElse { emptyList() }
    }

    private fun correctStartAndEndRects(rects: List<Rect>, frameWidthPx: Int): List<Rect> {
        if (rects.isEmpty() || frameWidthPx <= 0) return rects
        val corrected = rects.map { Rect(it) }.toMutableList()
        val thresholdPx = frameWidthPx * 0.1f

        corrected.minByOrNull { it.left }?.let { startRect ->
            if (startRect.left <= thresholdPx) {
                startRect.left = 0
            }
        }

        corrected.maxByOrNull { it.right }?.let { endRect ->
            if (endRect.right != frameWidthPx && kotlin.math.abs(endRect.right - frameWidthPx) <= thresholdPx) {
                endRect.right = frameWidthPx
            }
        }
        return corrected
    }

    internal class CaptionActionButton(context: Context, iconColor: Int) : View(context) {
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = iconColor
            style = Paint.Style.FILL
        }
        private val iconPath = Path()
        internal var touchRectInParent: Rect? = null
        private var clickedOnDown = false

        init {
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            background = selectableItemBackgroundBorderless(context)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val centerX = width / 2f
            val centerY = height / 2f
            val triangleWidth = minOf(width * 0.34f, height * 0.18f)
            val triangleHeight = triangleWidth * 0.62f
            iconPath.reset()
            iconPath.moveTo(centerX - triangleWidth / 2f, centerY - triangleHeight / 2f)
            iconPath.lineTo(centerX + triangleWidth / 2f, centerY - triangleHeight / 2f)
            iconPath.lineTo(centerX, centerY + triangleHeight / 2f)
            iconPath.close()
            canvas.drawPath(iconPath, iconPaint)
        }

        fun setDotColor(color: Int) {
            iconPaint.color = color
            invalidate()
        }

        override fun onHoverEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_HOVER_ENTER ||
                event.actionMasked == MotionEvent.ACTION_HOVER_EXIT
            ) {
                Log.d(
                    "CaptionBarUtils",
                    "action hover action=${event.actionMasked} x=${event.x.toInt()} y=${event.y.toInt()} hovered=$isHovered",
                )
            }
            return super.onHoverEvent(event)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (visibility != View.VISIBLE || !isShown || !isEnabled) return false
            val inside = isRawEventInsideTouchRect(event)
            if (event.actionMasked == MotionEvent.ACTION_DOWN ||
                event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                Log.d(
                    "CaptionBarUtils",
                    "action view touch action=${event.actionMasked} source=${event.source} tool=${event.getToolType(0)} buttons=${event.buttonState} raw=${event.rawX.toInt()},${event.rawY.toInt()} inside=$inside pressed=$isPressed",
                )
            }
            return when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!inside) return false
                    isPressed = true
                    clickedOnDown = true
                    performClick()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val wasPressed = isPressed
                    isPressed = false
                    if (inside && wasPressed && !clickedOnDown) {
                        performClick()
                    }
                    clickedOnDown = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    isPressed = false
                    clickedOnDown = false
                    true
                }
                else -> {
                    if (!inside && isPressed) {
                        isPressed = false
                    }
                    true
                }
            }
        }

        fun handleRawTouch(event: MotionEvent, touchRectInParent: Rect?): Boolean {
            if (visibility != View.VISIBLE || !isShown || !isEnabled) return false
            val bounds = rawTouchBounds(touchRectInParent)
            val inside = event.rawX >= bounds.left &&
                    event.rawX < bounds.right &&
                    event.rawY >= bounds.top &&
                    event.rawY < bounds.bottom
            if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP) {
                val loc = IntArray(2)
                getLocationOnScreen(loc)
                Log.d(
                    "CaptionBarUtils",
                    "action touch action=${event.actionMasked} source=${event.source} tool=${event.getToolType(0)} raw=${event.rawX.toInt()},${event.rawY.toInt()} viewBounds=${loc[0]},${loc[1]},${loc[0] + width},${loc[1] + height} touchBounds=${bounds.left},${bounds.top},${bounds.right},${bounds.bottom} inside=$inside pressed=$isPressed",
                )
            }
            if (!inside && !isPressed) return false
            return when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isPressed = true
                    clickedOnDown = true
                    performClick()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val wasPressed = isPressed
                    isPressed = false
                    if (inside && wasPressed && !clickedOnDown) {
                        performClick()
                    }
                    clickedOnDown = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    isPressed = false
                    clickedOnDown = false
                    true
                }
                else -> isPressed
            }
        }

        private fun isRawEventInsideTouchRect(event: MotionEvent): Boolean {
            val bounds = rawTouchBounds(touchRectInParent)
            return event.rawX >= bounds.left &&
                    event.rawX < bounds.right &&
                    event.rawY >= bounds.top &&
                    event.rawY < bounds.bottom
        }

        private fun rawTouchBounds(touchRectInParent: Rect?): Rect {
            val parentLoc = IntArray(2)
            val parentView = parent as? View
            if (parentView != null) {
                parentView.getLocationOnScreen(parentLoc)
            } else {
                getLocationOnScreen(parentLoc)
                return Rect(parentLoc[0], parentLoc[1], parentLoc[0] + width, parentLoc[1] + height)
            }
            val rect = touchRectInParent ?: Rect(left, top, right, bottom)
            return Rect(
                parentLoc[0] + rect.left,
                parentLoc[1] + rect.top,
                parentLoc[0] + rect.right,
                parentLoc[1] + rect.bottom,
            )
        }

        override fun performClick(): Boolean {
            Log.d("CaptionBarUtils", "action performClick")
            super.performClick()
            return true
        }
    }

    private fun selectableItemBackgroundBorderless(context: Context) =
        TypedValue().let { outValue ->
            context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true)
            context.getDrawable(outValue.resourceId)
        }

    private fun applyAlpha(color: Int, alpha: Float): Int {
        val alphaInt = (((color ushr 24) and 0xFF) * alpha).toInt().coerceIn(0, 255)
        return (color and 0x00FFFFFF) or (alphaInt shl 24)
    }
}
