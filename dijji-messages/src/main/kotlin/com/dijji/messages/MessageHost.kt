package com.dijji.messages

import android.app.Activity
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.dijji.sdk.Dijji
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Callback signature for the survey renderer to push answers/completes back
 * to dijji-core's Api.postSurvey. dijji-core wires this on init via reflection
 * (see Dijji.init), so dijji-messages stays unaware of OkHttp / Moshi / etc.
 */
public typealias SurveyPostCallback = (Map<String, Any?>) -> Unit

/**
 * In-app message host — renders 8 formats on top of the foreground activity.
 * Universal: works in View apps and Compose apps alike, drawn with plain
 * Android Views + Material Components. No image-loading dependency: a tiny
 * built-in HttpURLConnection-backed loader handles `image_url` fields.
 *
 * Called by the core SDK's InAppHandler when an inbox poll returns an action.
 *
 * Thread-safety: must be invoked on the main thread. InAppHandler posts to
 * the main looper before calling.
 */
public object MessageHost {

    private val imageExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dijji-img-loader").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    // ───── Dialog sizing helpers ─────
    //
    // Window.setLayout() only sticks once the window is ATTACHED. Calling it
    // while building the Dialog — before setContentView()/show() — is silently
    // discarded when the window attaches, and the dialog falls back to the
    // theme default of WRAP_CONTENT.
    //
    // That alone is survivable, but combined with a card whose children are
    // all MATCH_PARENT it is not: under a WRAP_CONTENT parent, MATCH_PARENT
    // children can't drive width, so the card collapses to the width of its
    // widest FIXED-size child — in practice the 32dp close button — and every
    // line of text wraps one or two characters wide. That is exactly what
    // Kaabil shipped on 2026-12-17.
    //
    // Rule: give the container/card explicit layout params, and call
    // expandDialog() AFTER show(), never during construction.

    /**
     * Height of the status bar (top=true) or navigation bar (top=false).
     *
     * Read from the platform's own dimen resources rather than WindowInsets:
     * rootWindowInsets is API 23 and these modules are consumed by apps on
     * minSdk 21, and insets are only populated once the view is attached —
     * we need the number before we attach. The resource lookup works on every
     * API level and is correct on effectively all devices; worst case on an
     * exotic cutout we are a few dp out, which a 16dp margin absorbs.
     */
    private fun systemBarInsetPx(activity: Activity, top: Boolean): Int = runCatching {
        val res = activity.resources
        val name = if (top) "status_bar_height" else "navigation_bar_height"
        val resId = res.getIdentifier(name, "dimen", "android")
        if (resId > 0) res.getDimensionPixelSize(resId) else 0
    }.getOrDefault(0)

    /** Centred-card width: screen minus margins, capped so tablets look sane. */
    private fun cardWidthPx(activity: Activity, marginDp: Int = 24, maxDp: Int = 420): Int {
        val dm = activity.resources.displayMetrics
        val available = dm.widthPixels - (2 * marginDp * dm.density).toInt()
        val cap = (maxDp * dm.density).toInt()
        val floor = (260 * dm.density).toInt()
        return minOf(available, cap).coerceAtLeast(minOf(floor, available))
    }

    /**
     * A CTA button that works in ANY host app.
     *
     * This used to be a MaterialButton. Material Components refuses to inflate
     * unless the host activity's theme descends from Theme.MaterialComponents,
     * and throws IllegalArgumentException from its constructor when it does
     * not. Kaabil's theme is Theme.AppCompat.Light.NoActionBar, so every
     * message carrying a CTA threw before it was ever attached — banner,
     * bottom sheet, modal, hero and countdown alike. Proven on an emulator
     * 2026-12-18: a banner with no cta_text rendered, the same banner with
     * cta_text did not.
     *
     * An analytics SDK must not dictate the host app's theme, and we already
     * draw every other surface ourselves with GradientDrawable. So the button
     * is drawn the same way: a plain TextView, no Material, no theme contract.
     */
    private fun ctaButton(
        activity: Activity,
        label: String,
        accent: Int,
        onClick: () -> Unit,
    ): TextView {
        val dp = activity.resources.displayMetrics.density
        return TextView(activity).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isClickable = true
            isFocusable = true
            setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (12 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 8 * dp
                setColor(accent)
            }
            setOnClickListener { onClick() }
        }
    }

    /** Must be called AFTER dialog.show() — see note above. */
    private fun expandDialog(dialog: android.app.Dialog) {
        runCatching {
            dialog.window?.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
        }
    }

    /**
     * Wrap a card in a vertical ScrollView so long copy scrolls instead of
     * being clipped off the bottom of the screen. The scroll view itself is
     * height-WRAP so short messages still sit centred rather than stretched.
     */
    private fun scrollWrap(activity: Activity, child: View, widthPx: Int): View =
        android.widget.ScrollView(activity).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            // The card draws an elevation shadow outside its own bounds; without
            // these two the ScrollView clips it and the card looks flat-edged.
            clipToPadding = false
            clipChildren = false
            layoutParams = LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(
                child,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

    /**
     * Pluggable POST sink for the in_app_survey renderer. dijji-core wires
     * this in [com.dijji.sdk.Dijji.init] (via reflection on the auto-generated
     * Java setter `setOnSurveyPost`) so SurveyView can fire-and-forget each
     * answer/complete without dijji-messages owning HTTP. Stays null if
     * dijji-core wasn't initialized (then survey posts silently no-op).
     */
    @JvmStatic
    public var onSurveyPost: SurveyPostCallback? = null

    /**
     * Render a message by config. Dispatches on action_type.
     * @param activity Activity whose decor view will host the overlay. Pass the
     *                 current foreground activity via Dijji.currentActivity().
     * @param messageId Opaque ID for outcome reporting (dismissed / clicked).
     * @param actionType One of: in_app_banner | in_app_bottom_sheet | in_app_modal
     *                          | in_app_hero | in_app_nps | in_app_reactions
     *                          | in_app_countdown | in_app_survey
     * @param cfg action_config map (title, body, cta_text, cta_url, image_url, etc.)
     */
    @JvmStatic
    public fun show(
        activity: Activity,
        messageId: String,
        actionType: String,
        cfg: Map<String, Any?>,
    ) {
        when (actionType) {
            "in_app_banner"        -> renderBanner(activity, messageId, cfg)
            "in_app_bottom_sheet"  -> renderBottomSheet(activity, messageId, cfg)
            "in_app_modal"         -> renderModal(activity, messageId, cfg)
            "in_app_hero"          -> renderHero(activity, messageId, cfg)
            "in_app_nps"           -> renderNps(activity, messageId, cfg)
            "in_app_reactions"     -> renderReactions(activity, messageId, cfg)
            "in_app_countdown"     -> renderCountdown(activity, messageId, cfg)
            "in_app_survey"        -> SurveyView.show(activity, messageId, cfg)
            else -> { /* silently ignore unknown; core logs */ }
        }
    }

    // ───── Banner: top or bottom strip, non-blocking ─────

    private fun renderBanner(activity: Activity, id: String, cfg: Map<String, Any?>) {
        val root = activity.window.decorView as? ViewGroup ?: return
        val title = cfg["title"]?.toString().orEmpty()
        val body  = cfg["body"]?.toString().orEmpty()
        val ctaText = cfg["cta_text"]?.toString()
        val imageUrl = cfg["image_url"]?.toString()
        val position = (cfg["position"]?.toString() ?: "top").lowercase()
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7C3AED.toInt())

        val dp = activity.resources.displayMetrics.density
        val pad = (14 * dp).toInt()

        // Container is VERTICAL: a content row, then the CTA on its own row.
        //
        // It used to be one HORIZONTAL row holding everything, with the text
        // column on weight=1 and the CTA at WRAP_CONTENT. A weighted child
        // only gets what its fixed-width siblings leave behind, and a CTA
        // like "JOIN LIVE WEBINAR" measures ~192dp once MaterialButton adds
        // its 24dp side padding. On a 392dp phone that left about 30dp for
        // the text, so every line wrapped after three or four characters.
        //
        // Giving the CTA its own row is also what the Material banner spec
        // does, and it stops CTA length from being able to break the layout.
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(Color.parseColor("#111118"))
                setStroke((1 * dp).toInt(), accent and 0x40FFFFFF.toInt())
            }
            elevation = 16 * dp
        }

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        container.addView(row)

        val accentBar = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams((3 * dp).toInt(), (40 * dp).toInt()).apply {
                marginEnd = (12 * dp).toInt()
            }
            background = ColorDrawable(accent)
        }
        row.addView(accentBar)

        // Optional left thumbnail
        if (!imageUrl.isNullOrBlank()) {
            val thumb = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams((40 * dp).toInt(), (40 * dp).toInt()).apply {
                    marginEnd = (10 * dp).toInt()
                }
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply {
                    cornerRadius = 8 * dp
                    setColor(Color.parseColor("#1a1a24"))
                }
            }
            row.addView(thumb)
            loadImageInto(thumb, imageUrl)
        }

        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // min-width 0 so the weighted column can actually shrink below its
            // content width instead of pushing the row wider than the screen.
            minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        if (title.isNotBlank()) {
            textCol.addView(TextView(activity).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                // Bounded, or a long headline turns a banner into a wall.
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        if (body.isNotBlank()) {
            textCol.addView(TextView(activity).apply {
                text = body
                setTextColor(Color.parseColor("#D1D5DB"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        row.addView(textCol)

        // We attach to the decor view, which spans the WHOLE screen including
        // the status and navigation bars. A flat 16dp top margin therefore put
        // the banner underneath the status bar and clipped its first line.
        // Offset by the real system-bar height.
        val frame = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            val atBottom = position == "bottom"
            gravity = if (atBottom) Gravity.BOTTOM else Gravity.TOP
            val margin = (16 * dp).toInt()
            val inset = systemBarInsetPx(activity, top = !atBottom)
            setMargins(
                margin,
                if (atBottom) margin else margin + inset,
                margin,
                if (atBottom) margin + inset else margin
            )
        }

        val closeBtn = ImageButton(activity).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.parseColor("#6b7280"))
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams((32 * dp).toInt(), (32 * dp).toInt())
            setOnClickListener {
                Dijji.trackPushEvent("in_app_dismissed", pushId = id)
                (container.parent as? ViewGroup)?.removeView(container)
            }
        }
        row.addView(closeBtn)

        // CTA on its own row, right-aligned. WRAP_CONTENT so a short label
        // ("Open") stays compact, but it can never starve the text above it:
        // a long label just grows leftward and is capped by the container.
        if (!ctaText.isNullOrBlank()) {
            container.addView(
                ctaButton(activity, ctaText, accent) {
                    Dijji.trackPushEvent("in_app_clicked", pushId = id)
                    navigateDeepLink(activity, cfg["cta_url"]?.toString())
                    (container.parent as? ViewGroup)?.removeView(container)
                }.apply {
                    val lp = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    lp.gravity = Gravity.END
                    lp.topMargin = (10 * dp).toInt()
                    layoutParams = lp
                }
            )
        }

        root.addView(container, frame)
        Dijji.trackPushEvent("in_app_shown", pushId = id)

        // Auto-dismiss. The composer has always offered a `duration_ms` field
        // and this renderer has always ignored it, so every banner sat on the
        // screen until the user found the close button. 0 / absent = sticky.
        val durationMs = (cfg["duration_ms"] as? Number)?.toLong()
            ?: cfg["duration_ms"]?.toString()?.toLongOrNull()
        if (durationMs != null && durationMs > 0) {
            mainHandler.postDelayed({
                runCatching { (container.parent as? ViewGroup)?.removeView(container) }
            }, durationMs.coerceIn(1_000L, 60_000L))
        }
    }

    // ───── Bottom sheet: image + title + body + optional CTA ─────

    private fun renderBottomSheet(activity: Activity, id: String, cfg: Map<String, Any?>) {
        val title = cfg["title"]?.toString().orEmpty()
        val body  = cfg["body"]?.toString().orEmpty()
        val ctaText = cfg["cta_text"]?.toString()
        val ctaUrl  = cfg["cta_url"]?.toString()
        val imageUrl = cfg["image_url"]?.toString()
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7C3AED.toInt())

        val dialog = BottomSheetDialog(activity)
        val dp = activity.resources.displayMetrics.density
        val pad = (24 * dp).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                val r = 16 * dp
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(Color.parseColor("#0F0F18"))
            }
        }

        if (!imageUrl.isNullOrBlank()) {
            val imgWrap = FrameLayout(activity).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 12 * dp
                    setColor(Color.parseColor("#1a1a24"))
                }
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, (180 * dp).toInt()
                ).apply { bottomMargin = (16 * dp).toInt() }
            }
            val img = ImageView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            imgWrap.addView(img)
            root.addView(imgWrap)
            loadImageInto(img, imageUrl)
        }

        if (title.isNotBlank()) {
            root.addView(TextView(activity).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = (8 * dp).toInt()
                layoutParams = lp
            })
        }
        if (body.isNotBlank()) {
            root.addView(TextView(activity).apply {
                text = body
                setTextColor(Color.parseColor("#D1D5DB"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = (20 * dp).toInt()
                layoutParams = lp
            })
        }

        if (!ctaText.isNullOrBlank()) {
            root.addView(
                ctaButton(activity, ctaText, accent) {
                    Dijji.trackPushEvent("in_app_clicked", pushId = id)
                    navigateDeepLink(activity, ctaUrl)
                    dialog.dismiss()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, (48 * dp).toInt()
                    )
                }
            )
        }

        dialog.setContentView(root)
        dialog.setOnCancelListener {
            Dijji.trackPushEvent("in_app_dismissed", pushId = id)
        }
        dialog.show()
        Dijji.trackPushEvent("in_app_shown", pushId = id)
    }

    // ───── Modal: full-screen overlay for critical prompts ─────

    private fun renderModal(activity: Activity, id: String, cfg: Map<String, Any?>) {
        val title = cfg["title"]?.toString().orEmpty()
        val body  = cfg["body"]?.toString().orEmpty()
        val ctaText = cfg["cta_text"]?.toString()
        val ctaUrl  = cfg["cta_url"]?.toString()
        val imageUrl = cfg["image_url"]?.toString()
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7C3AED.toInt())

        val dialog = android.app.Dialog(activity).apply {
            window?.requestFeature(android.view.Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#CC000000")))
            setCancelable(true)
        }

        val dp = activity.resources.displayMetrics.density
        val pad = (28 * dp).toInt()
        val cardW = cardWidthPx(activity)

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                cardW, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            background = GradientDrawable().apply {
                cornerRadius = 20 * dp
                setColor(Color.parseColor("#0F0F18"))
                setStroke((1 * dp).toInt(), Color.parseColor("#2a2a3a"))
            }
            elevation = 32 * dp
            clipToOutline = true
        }

        if (!imageUrl.isNullOrBlank()) {
            val img = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, (180 * dp).toInt()
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1a1a24"))
                }
            }
            card.addView(img)
            loadImageInto(img, imageUrl)
        }

        val cardInner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val close = ImageButton(activity).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.parseColor("#6b7280"))
            setBackgroundColor(Color.TRANSPARENT)
            val lp = LinearLayout.LayoutParams((32 * dp).toInt(), (32 * dp).toInt())
            lp.gravity = Gravity.END
            layoutParams = lp
            setOnClickListener {
                Dijji.trackPushEvent("in_app_dismissed", pushId = id)
                dialog.dismiss()
            }
        }
        cardInner.addView(close)

        if (title.isNotBlank()) {
            cardInner.addView(TextView(activity).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER_HORIZONTAL
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                layoutParams = lp
            })
        }
        if (body.isNotBlank()) {
            cardInner.addView(TextView(activity).apply {
                text = body
                setTextColor(Color.parseColor("#D1D5DB"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER_HORIZONTAL
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.topMargin = (12 * dp).toInt()
                lp.bottomMargin = (24 * dp).toInt()
                layoutParams = lp
            })
        }

        if (!ctaText.isNullOrBlank()) {
            cardInner.addView(
                ctaButton(activity, ctaText, accent) {
                    Dijji.trackPushEvent("in_app_clicked", pushId = id)
                    navigateDeepLink(activity, ctaUrl)
                    dialog.dismiss()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, (48 * dp).toInt()
                    )
                }
            )
        }

        card.addView(cardInner)
        container.addView(scrollWrap(activity, card, cardW))
        dialog.setContentView(container)
        dialog.setOnCancelListener {
            Dijji.trackPushEvent("in_app_dismissed", pushId = id)
        }
        dialog.show()
        expandDialog(dialog)   // AFTER show() — see cardWidthPx/expandDialog notes
        Dijji.trackPushEvent("in_app_shown", pushId = id)
    }

    // ───── Hero: full-bleed takeover with hero image + dual CTA ─────

    private fun renderHero(activity: Activity, id: String, cfg: Map<String, Any?>) {
        val title = cfg["title"]?.toString().orEmpty()
        val body  = cfg["body"]?.toString().orEmpty()
        val ctaText = cfg["cta_text"]?.toString()
        val ctaUrl  = cfg["cta_url"]?.toString()
        val secondaryCta = cfg["secondary_cta_text"]?.toString()
        val imageUrl = cfg["image_url"]?.toString()
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7C3AED.toInt())

        val dialog = android.app.Dialog(activity).apply {
            window?.requestFeature(android.view.Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#CC000000")))
            setCancelable(true)
        }

        val dp = activity.resources.displayMetrics.density
        val pad = (24 * dp).toInt()
        val cardW = cardWidthPx(activity)

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                cardW, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            background = GradientDrawable().apply {
                cornerRadius = 24 * dp
                setColor(Color.parseColor("#12121C"))
            }
            elevation = 32 * dp
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { /* let card hug content */ }
        }

        // Hero image area with gradient overlay
        val imgFrame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (260 * dp).toInt()
            )
            background = GradientDrawable().apply {
                setColor(accent and 0x33FFFFFF.toInt())
            }
        }
        if (!imageUrl.isNullOrBlank()) {
            val img = ImageView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            imgFrame.addView(img)
            loadImageInto(img, imageUrl)
        }
        // Gradient veil for legibility
        val veil = View(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, Color.parseColor("#D912121C"))
            )
        }
        imgFrame.addView(veil)

        // Top-right close
        val close = ImageButton(activity).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#59000000"))
            }
            val lp = FrameLayout.LayoutParams((36 * dp).toInt(), (36 * dp).toInt()).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = (12 * dp).toInt()
                marginEnd = (12 * dp).toInt()
            }
            layoutParams = lp
            setOnClickListener { dialog.dismiss() }
        }
        imgFrame.addView(close)
        card.addView(imgFrame)

        val cardInner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (22 * dp).toInt(), pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        if (title.isNotBlank()) {
            cardInner.addView(TextView(activity).apply {
                text = title
                setTextColor(Color.parseColor("#F5F5FA"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER_HORIZONTAL
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                layoutParams = lp
            })
        }
        if (body.isNotBlank()) {
            cardInner.addView(TextView(activity).apply {
                text = body
                setTextColor(Color.parseColor("#B5B5C8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                gravity = Gravity.CENTER_HORIZONTAL
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.topMargin = (10 * dp).toInt()
                lp.bottomMargin = (22 * dp).toInt()
                layoutParams = lp
            })
        }
        if (!ctaText.isNullOrBlank()) {
            cardInner.addView(
                ctaButton(activity, ctaText, accent) {
                    Dijji.trackPushEvent("in_app_clicked", pushId = id)
                    navigateDeepLink(activity, ctaUrl)
                    dialog.dismiss()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, (52 * dp).toInt()
                    )
                }
            )
        }
        if (!secondaryCta.isNullOrBlank()) {
            cardInner.addView(TextView(activity).apply {
                text = secondaryCta
                setTextColor(Color.parseColor("#7A7A90"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, (44 * dp).toInt()
                )
                lp.topMargin = (8 * dp).toInt()
                layoutParams = lp
                setOnClickListener {
                    Dijji.trackPushEvent("in_app_clicked", pushId = id, extra = mapOf("choice" to "secondary"))
                    dialog.dismiss()
                }
            })
        }

        card.addView(cardInner)
        container.addView(scrollWrap(activity, card, cardW))
        dialog.setContentView(container)
        dialog.setOnCancelListener {
            Dijji.trackPushEvent("in_app_dismissed", pushId = id)
        }
        dialog.show()
        expandDialog(dialog)   // AFTER show() — see cardWidthPx/expandDialog notes
        Dijji.trackPushEvent("in_app_shown", pushId = id)
    }

    // ───── NPS: 0-10 colour-graded score sheet ─────

    private fun renderNps(activity: Activity, id: String, cfg: Map<String, Any?>) {
        val question = cfg["question"]?.toString() ?: "How likely are you to recommend us?"
        val lowLabel  = cfg["low_label"]?.toString() ?: "Not likely"
        val highLabel = cfg["high_label"]?.toString() ?: "Extremely likely"
        val thanks    = cfg["thanks"]?.toString() ?: "Thanks for the feedback!"
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7C3AED.toInt())

        val dialog = BottomSheetDialog(activity)
        val dp = activity.resources.displayMetrics.density
        val pad = (24 * dp).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                val r = 16 * dp
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(Color.parseColor("#0F0F18"))
            }
        }

        // Track whether user has submitted to swap UI to thank-you state
        val contentSwitcher = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Question state
        val questionView = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        questionView.addView(TextView(activity).apply {
            text = question
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER_HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = (18 * dp).toInt()
            layoutParams = lp
        })

        val scoresRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        for (i in 0..10) {
            val color = when {
                i <= 6 -> 0xFFE57373.toInt()
                i <= 8 -> 0xFFFFB74D.toInt()
                else   -> 0xFF66BB6A.toInt()
            }
            scoresRow.addView(TextView(activity).apply {
                text = i.toString()
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                val lp = LinearLayout.LayoutParams(0, (40 * dp).toInt(), 1f)
                lp.marginStart = if (i == 0) 0 else (3 * dp).toInt()
                layoutParams = lp
                background = GradientDrawable().apply {
                    cornerRadius = 8 * dp
                    setColor(color and 0x33FFFFFF.toInt())
                    setStroke((1 * dp).toInt(), color)
                }
                setOnClickListener {
                    Dijji.trackPushEvent("__dijji_nps_submitted",
                        pushId = id,
                        extra = mapOf("score" to i))
                    // Swap to thanks
                    contentSwitcher.removeAllViews()
                    val thanksView = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        setPadding(0, (22 * dp).toInt(), 0, (22 * dp).toInt())
                    }
                    thanksView.addView(TextView(activity).apply {
                        text = "✓"
                        setTextColor(accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 36f)
                        gravity = Gravity.CENTER
                    })
                    thanksView.addView(TextView(activity).apply {
                        text = thanks
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        gravity = Gravity.CENTER
                        val lp = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                        lp.topMargin = (12 * dp).toInt()
                        layoutParams = lp
                    })
                    contentSwitcher.addView(thanksView)
                    mainHandler.postDelayed({ runCatching { dialog.dismiss() } }, 1400L)
                }
            })
        }
        questionView.addView(scoresRow)

        val labelsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = (10 * dp).toInt()
            layoutParams = lp
        }
        labelsRow.addView(TextView(activity).apply {
            text = lowLabel
            setTextColor(Color.parseColor("#7A7A90"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        labelsRow.addView(TextView(activity).apply {
            text = highLabel
            setTextColor(Color.parseColor("#7A7A90"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        questionView.addView(labelsRow)

        contentSwitcher.addView(questionView)
        root.addView(contentSwitcher)

        dialog.setContentView(root)
        dialog.setOnCancelListener {
            Dijji.trackPushEvent("in_app_dismissed", pushId = id)
        }
        dialog.show()
        Dijji.trackPushEvent("in_app_shown", pushId = id)
    }

    // ───── Reactions: emoji feedback bar ─────

    private fun renderReactions(activity: Activity, id: String, cfg: Map<String, Any?>) {
        val question = cfg["question"]?.toString() ?: "How was that?"
        val thanks   = cfg["thanks"]?.toString() ?: "Thanks 🙏"
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7C3AED.toInt())
        val rawEmojis = cfg["emojis"]
        val emojis: List<String> = when (rawEmojis) {
            is List<*> -> rawEmojis.filterIsInstance<String>().filter { it.isNotEmpty() }
            else -> emptyList()
        }.ifEmpty { listOf("😍", "🙂", "😐", "😕") }

        val dialog = BottomSheetDialog(activity)
        val dp = activity.resources.displayMetrics.density
        val pad = (24 * dp).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                val r = 16 * dp
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(Color.parseColor("#0F0F18"))
            }
        }

        val switcher = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val questionView = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        questionView.addView(TextView(activity).apply {
            text = question
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER_HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = (16 * dp).toInt()
            layoutParams = lp
        })

        val emojiRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        emojis.forEachIndexed { idx, emoji ->
            emojiRow.addView(TextView(activity).apply {
                text = emoji
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 36f)
                gravity = Gravity.CENTER
                setPadding((10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt())
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.marginStart = (4 * dp).toInt()
                lp.marginEnd = (4 * dp).toInt()
                layoutParams = lp
                isClickable = true
                setOnClickListener {
                    Dijji.trackPushEvent("__dijji_reaction_submitted",
                        pushId = id,
                        extra = mapOf("reaction" to emoji, "index" to idx))
                    switcher.removeAllViews()
                    val thanksView = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        setPadding(0, (10 * dp).toInt(), 0, (10 * dp).toInt())
                    }
                    thanksView.addView(TextView(activity).apply {
                        text = emoji
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 56f)
                        gravity = Gravity.CENTER
                    })
                    thanksView.addView(TextView(activity).apply {
                        text = thanks
                        setTextColor(accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        gravity = Gravity.CENTER
                        val lp = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                        lp.topMargin = (10 * dp).toInt()
                        layoutParams = lp
                    })
                    switcher.addView(thanksView)
                    mainHandler.postDelayed({ runCatching { dialog.dismiss() } }, 1100L)
                }
            })
        }
        questionView.addView(emojiRow)

        switcher.addView(questionView)
        root.addView(switcher)

        dialog.setContentView(root)
        dialog.setOnCancelListener {
            Dijji.trackPushEvent("in_app_dismissed", pushId = id)
        }
        dialog.show()
        Dijji.trackPushEvent("in_app_shown", pushId = id)
    }

    // ───── Countdown: live ticker urgency modal ─────

    private fun renderCountdown(activity: Activity, id: String, cfg: Map<String, Any?>) {
        val title = cfg["title"]?.toString().orEmpty()
        val body  = cfg["body"]?.toString().orEmpty()
        val ctaText = cfg["cta_text"]?.toString()
        val ctaUrl  = cfg["cta_url"]?.toString()
        val endedText = cfg["ended_text"]?.toString() ?: "Time's up."
        val imageUrl = cfg["image_url"]?.toString()
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7C3AED.toInt())

        val deadlineMs = parseDeadline(cfg["deadline"])
        if (deadlineMs == null) return

        val dialog = android.app.Dialog(activity).apply {
            window?.requestFeature(android.view.Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#CC000000")))
            setCancelable(true)
        }

        val dp = activity.resources.displayMetrics.density
        val pad = (24 * dp).toInt()
        val cardW = cardWidthPx(activity)

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                cardW, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            background = GradientDrawable().apply {
                cornerRadius = 20 * dp
                setColor(Color.parseColor("#0F0F18"))
            }
            elevation = 32 * dp
            clipToOutline = true
        }

        if (!imageUrl.isNullOrBlank()) {
            val img = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, (180 * dp).toInt()
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            card.addView(img)
            loadImageInto(img, imageUrl)
        }

        val cardInner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        if (title.isNotBlank()) {
            cardInner.addView(TextView(activity).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER_HORIZONTAL
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = (16 * dp).toInt()
                layoutParams = lp
            })
        }

        // Timer cells (D : HH : MM : SS) — values updated each second
        val timerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            layoutParams = lp
        }
        val cellD = makeTimerCell(activity, "0", "d", accent)
        val cellH = makeTimerCell(activity, "00", "h", accent)
        val cellM = makeTimerCell(activity, "00", "m", accent)
        val cellS = makeTimerCell(activity, "00", "s", accent)
        timerRow.addView(cellD)
        timerRow.addView(makeColon(activity))
        timerRow.addView(cellH)
        timerRow.addView(makeColon(activity))
        timerRow.addView(cellM)
        timerRow.addView(makeColon(activity))
        timerRow.addView(cellS)
        cardInner.addView(timerRow)

        val endedView = TextView(activity).apply {
            text = endedText
            setTextColor(Color.parseColor("#E57373"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            layoutParams = lp
        }
        cardInner.addView(endedView)

        if (body.isNotBlank()) {
            cardInner.addView(TextView(activity).apply {
                text = body
                setTextColor(Color.parseColor("#B5B5C8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                gravity = Gravity.CENTER_HORIZONTAL
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.topMargin = (16 * dp).toInt()
                layoutParams = lp
            })
        }

        val ctaBtn = if (!ctaText.isNullOrBlank()) {
            ctaButton(activity, ctaText, accent) {
                Dijji.trackPushEvent("in_app_clicked", pushId = id)
                navigateDeepLink(activity, ctaUrl)
                dialog.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, (52 * dp).toInt()
                ).apply { topMargin = (22 * dp).toInt() }
            }
        } else null
        if (ctaBtn != null) cardInner.addView(ctaBtn)

        card.addView(cardInner)
        container.addView(scrollWrap(activity, card, cardW))
        dialog.setContentView(container)
        dialog.setOnCancelListener {
            Dijji.trackPushEvent("in_app_dismissed", pushId = id)
        }

        // Tick every second; cancel when dialog dismisses
        val tick = object : Runnable {
            override fun run() {
                val remaining = deadlineMs - System.currentTimeMillis()
                if (remaining <= 0L) {
                    timerRow.visibility = View.GONE
                    endedView.visibility = View.VISIBLE
                    ctaBtn?.isEnabled = false
                    return
                }
                val totalSecs = remaining / 1000L
                val days  = totalSecs / 86400L
                val hours = (totalSecs / 3600L) % 24L
                val mins  = (totalSecs / 60L) % 60L
                val secs  = totalSecs % 60L
                (cellD.getChildAt(0) as TextView).text = days.toString()
                cellD.visibility = if (days > 0) View.VISIBLE else View.GONE
                (cellH.getChildAt(0) as TextView).text = hours.toString().padStart(2, '0')
                (cellM.getChildAt(0) as TextView).text = mins.toString().padStart(2, '0')
                (cellS.getChildAt(0) as TextView).text = secs.toString().padStart(2, '0')
                mainHandler.postDelayed(this, 1000L)
            }
        }
        dialog.setOnDismissListener { mainHandler.removeCallbacks(tick) }
        tick.run()

        dialog.show()
        expandDialog(dialog)   // AFTER show() — see cardWidthPx/expandDialog notes
        Dijji.trackPushEvent("in_app_shown", pushId = id)
    }

    private fun makeTimerCell(activity: Activity, value: String, label: String, accent: Int): LinearLayout {
        val dp = activity.resources.displayMetrics.density
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.marginStart = (4 * dp).toInt()
            lp.marginEnd = (4 * dp).toInt()
            layoutParams = lp
            addView(TextView(activity).apply {
                text = value
                setTextColor(accent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    cornerRadius = 8 * dp
                    setColor(accent and 0x1FFFFFFF.toInt())
                    setStroke((1 * dp).toInt(), accent and 0x66FFFFFF.toInt())
                }
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
            })
            addView(TextView(activity).apply {
                text = label
                setTextColor(Color.parseColor("#7A7A90"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                gravity = Gravity.CENTER
                val lp2 = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp2.topMargin = (4 * dp).toInt()
                layoutParams = lp2
            })
        }
    }

    private fun makeColon(activity: Activity): TextView {
        val dp = activity.resources.displayMetrics.density
        return TextView(activity).apply {
            text = ":"
            setTextColor(Color.parseColor("#4A4A5C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = (12 * dp).toInt()
            layoutParams = lp
        }
    }

    // ───── helpers ─────

    /**
     * Resolves a deadline config value into epoch ms. Accepts:
     *  - ISO-8601 strings (`2026-05-01T18:00:00Z`)
     *  - Relative offsets (`+24 hours`, `+30 minutes`, `+3 days`)
     *  - Unix-seconds number
     *  Returns null when unparseable — caller drops the message rather than
     *  rendering a broken timer.
     */
    private fun parseDeadline(raw: Any?): Long? {
        if (raw == null) return null
        if (raw is Number) return raw.toLong() * 1000L
        if (raw !is String || raw.isEmpty()) return null
        val s = raw.trim()
        if (s.startsWith("+")) {
            val match = Regex("^\\+\\s*(\\d+)\\s*(second|minute|hour|day|week)s?$",
                RegexOption.IGNORE_CASE).find(s) ?: return null
            val n = match.groupValues[1].toLong()
            val unit = match.groupValues[2].lowercase()
            val ms = when (unit) {
                "second" -> n * 1000L
                "minute" -> n * 60_000L
                "hour"   -> n * 3_600_000L
                "day"    -> n * 86_400_000L
                "week"   -> n * 604_800_000L
                else -> return null
            }
            return System.currentTimeMillis() + ms
        }
        return runCatching {
            java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli()
        }.recoverCatching {
            java.time.Instant.parse(s).toEpochMilli()
        }.getOrNull()
    }

    /**
     * Async image loader — fetches via HttpURLConnection, decodes to Bitmap on
     * a background thread, posts back to the ImageView on main. Fail-soft: any
     * exception leaves the placeholder background and never throws to caller.
     * No third-party dependency to keep the SDK lean.
     */
    private fun loadImageInto(target: ImageView, url: String) {
        imageExec.execute {
            runCatching {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 8000
                conn.requestMethod = "GET"
                conn.connect()
                if (conn.responseCode in 200..299) {
                    val bm = BitmapFactory.decodeStream(conn.inputStream)
                    if (bm != null) {
                        mainHandler.post { target.setImageBitmap(bm) }
                    }
                }
                conn.disconnect()
            }
        }
    }

    private fun navigateDeepLink(activity: Activity, url: String?) {
        if (url.isNullOrBlank() || url == "#close") return
        runCatching {
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.startActivity(intent)
        }
    }

    private fun parseColor(hex: String?, fallback: Int): Int {
        if (hex.isNullOrBlank()) return fallback
        return runCatching { Color.parseColor(hex) }.getOrDefault(fallback)
    }
}
