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

    // ───── Light-surface building blocks ─────
    //
    // These mirror the dashboard preview's CSS exactly, so what a marketer
    // sees in triggers/playground.php is what the phone draws. Keep them in
    // step: if the preview CSS changes, change these.

    /** .tpgm-sheet — white, 16dp top corners, 18dp padding. */
    private fun sheetSurface(activity: Activity, pad: Int): LinearLayout {
        val dp = activity.resources.displayMetrics.density
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                val r = 16 * dp
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(Color.WHITE)
            }
        }
    }

    /** .tpgm-sheet .grab — 36x4, #ddd, centred, 14dp below. */
    private fun grabHandle(activity: Activity): View {
        val dp = activity.resources.displayMetrics.density
        return View(activity).apply {
            layoutParams = LinearLayout.LayoutParams((36 * dp).toInt(), (4 * dp).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (14 * dp).toInt()
            }
            background = GradientDrawable().apply {
                cornerRadius = 2 * dp
                setColor(Color.parseColor("#DDDDDD"))
            }
        }
    }

    /** h3 — #111, 600 weight. */
    private fun sheetTitle(activity: Activity, text: String, sp: Float, marginBottom: Int): TextView =
        TextView(activity).apply {
            this.text = text
            setTextColor(Color.parseColor("#111111"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = marginBottom }
        }

    /** p — 13px, grey, line-height 1.5. */
    private fun sheetBody(activity: Activity, text: String, hex: String, marginBottom: Int): TextView =
        TextView(activity).apply {
            this.text = text
            setTextColor(Color.parseColor(hex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setLineSpacing(0f, 1.5f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = marginBottom }
        }

    /** .cta on a light surface — full width, accent fill, white label, r8. */
    private fun lightCta(
        activity: Activity, label: String, accent: Int, onClick: () -> Unit
    ): TextView {
        val dp = activity.resources.displayMetrics.density
        return TextView(activity).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isClickable = true
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 8 * dp
                setColor(accent)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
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

    /**
     * Banner — matches the dashboard preview (.tpgm-banner in triggers/playground.php):
     *
     *     background: var(--acc);  color:#fff;  padding:14px 16px;
     *     left:0; right:0; top:40px        (edge to edge, under the status bar)
     *     .ttl 14px/600               .bdy 12px, opacity .9
     *
     * It used to draw a near-black #111118 card with the accent reduced to a
     * 3dp edge, inset by 16dp margins. Nobody designed that: the dashboard has
     * always previewed an accent-filled, edge-to-edge strip, so a marketer
     * picking #7088FF got a black card with a thin blue line. Kaabil, 2026-12.
     *
     * The preview shows title + body only, but the trigger form also offers
     * image_url and cta_text for this format, so both are rendered here --
     * styled for an accent background (white pill CTA, accent label).
     */
    private fun renderBanner(activity: Activity, id: String, cfg: Map<String, Any?>) {
        val root = activity.window.decorView as? ViewGroup ?: return
        val title = cfg["title"]?.toString().orEmpty()
        val body  = cfg["body"]?.toString().orEmpty()
        val ctaText = cfg["cta_text"]?.toString()
        val imageUrl = cfg["image_url"]?.toString()
        val position = (cfg["position"]?.toString() ?: "top").lowercase()
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7A8CFF.toInt())

        val dp = activity.resources.displayMetrics.density
        val padH = (16 * dp).toInt()
        val padV = (14 * dp).toInt()
        val atBottom = position == "bottom"
        val inset = systemBarInsetPx(activity, top = !atBottom)

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(accent)
            elevation = 12 * dp
            setPadding(
                padH,
                if (atBottom) padV else padV + inset,
                padH,
                if (atBottom) padV + inset else padV
            )
        }

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        container.addView(row)

        if (!imageUrl.isNullOrBlank()) {
            val thumb = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams((40 * dp).toInt(), (40 * dp).toInt()).apply {
                    marginEnd = (10 * dp).toInt()
                }
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply {
                    cornerRadius = 8 * dp
                    setColor(Color.parseColor("#33FFFFFF"))
                }
                clipToOutline = true
            }
            row.addView(thumb)
            loadImageInto(thumb, imageUrl)
        }

        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        if (title.isNotBlank()) {
            textCol.addView(TextView(activity).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        if (body.isNotBlank()) {
            textCol.addView(TextView(activity).apply {
                text = body
                setTextColor(Color.WHITE)
                alpha = 0.9f
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        row.addView(textCol)

        val closeBtn = ImageButton(activity).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.WHITE)
            alpha = 0.75f
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams((30 * dp).toInt(), (30 * dp).toInt())
            setOnClickListener {
                Dijji.trackPushEvent("in_app_dismissed", pushId = id)
                (container.parent as? ViewGroup)?.removeView(container)
            }
        }
        row.addView(closeBtn)

        // White pill on the accent field — an accent-on-accent button would vanish.
        if (!ctaText.isNullOrBlank()) {
            container.addView(TextView(activity).apply {
                text = ctaText
                setTextColor(accent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                isClickable = true
                setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 8 * dp
                    setColor(Color.WHITE)
                }
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.gravity = Gravity.END
                lp.topMargin = (10 * dp).toInt()
                layoutParams = lp
                setOnClickListener {
                    Dijji.trackPushEvent("in_app_clicked", pushId = id)
                    navigateDeepLink(activity, cfg["cta_url"]?.toString())
                    (container.parent as? ViewGroup)?.removeView(container)
                }
            })
        }

        val frame = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = if (atBottom) Gravity.BOTTOM else Gravity.TOP }

        root.addView(container, frame)
        Dijji.trackPushEvent("in_app_shown", pushId = id)

        val durationMs = (cfg["duration_ms"] as? Number)?.toLong()
            ?: cfg["duration_ms"]?.toString()?.toLongOrNull()
        if (durationMs != null && durationMs > 0) {
            mainHandler.postDelayed({
                runCatching { (container.parent as? ViewGroup)?.removeView(container) }
            }, durationMs.coerceIn(1_000L, 60_000L))
        }
    }

    /**
     * Bottom sheet — matches .tpgm-sheet in the dashboard preview:
     *   background:#fff; color:#111; radius 16/16/0/0; padding:18px
     *   .grab 36x4 #ddd      .img h130 r10 mb14
     *   h3 18px/600 mb6      p 13px #666 line-height 1.5 mb16
     *   .cta block, accent bg, #fff, r8, p12, 500
     * (was a near-black #0F0F18 sheet — see renderBanner for the why)
     */
    private fun renderBottomSheet(activity: Activity, id: String, cfg: Map<String, Any?>) {
        val title = cfg["title"]?.toString().orEmpty()
        val body  = cfg["body"]?.toString().orEmpty()
        val ctaText = cfg["cta_text"]?.toString()
        val ctaUrl  = cfg["cta_url"]?.toString()
        val imageUrl = cfg["image_url"]?.toString()
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7A8CFF.toInt())

        val dialog = BottomSheetDialog(activity)
        val dp = activity.resources.displayMetrics.density
        val pad = (18 * dp).toInt()

        val root = sheetSurface(activity, pad)
        root.addView(grabHandle(activity))

        if (!imageUrl.isNullOrBlank()) {
            val img = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, (130 * dp).toInt()
                ).apply { bottomMargin = (14 * dp).toInt() }
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply {
                    cornerRadius = 10 * dp
                    setColor(Color.parseColor("#ECECEF"))
                }
                clipToOutline = true
            }
            root.addView(img)
            loadImageInto(img, imageUrl)
        }
        if (title.isNotBlank()) root.addView(sheetTitle(activity, title, 18f, (6 * dp).toInt()))
        if (body.isNotBlank())  root.addView(sheetBody(activity, body, "#666666", (16 * dp).toInt()))
        if (!ctaText.isNullOrBlank()) {
            root.addView(lightCta(activity, ctaText, accent) {
                Dijji.trackPushEvent("in_app_clicked", pushId = id)
                navigateDeepLink(activity, ctaUrl)
                dialog.dismiss()
            })
        }

        dialog.setContentView(root)
        dialog.setOnCancelListener { Dijji.trackPushEvent("in_app_dismissed", pushId = id) }
        dialog.show()
        Dijji.trackPushEvent("in_app_shown", pushId = id)
    }

    /**
     * Modal — matches .tpgm-modal / .tpgm-scrim in the dashboard preview:
     *   scrim rgba(0,0,0,0.45);  card #fff, #111 text, radius 14
     *   .img h120 (full bleed)   .c padding 18
     *   h3 17px/600 mb8          p 13px #555 line-height 1.5 mb16
     *   .cta block, accent, #fff, r8, p11, 500, 13px
     */
    private fun renderModal(activity: Activity, id: String, cfg: Map<String, Any?>) {
        val title = cfg["title"]?.toString().orEmpty()
        val body  = cfg["body"]?.toString().orEmpty()
        val ctaText = cfg["cta_text"]?.toString()
        val ctaUrl  = cfg["cta_url"]?.toString()
        val imageUrl = cfg["image_url"]?.toString()
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7A8CFF.toInt())

        val dialog = android.app.Dialog(activity).apply {
            window?.requestFeature(android.view.Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#73000000"))) // 0.45 alpha
            setCancelable(true)
        }

        val dp = activity.resources.displayMetrics.density
        val cardW = cardWidthPx(activity, marginDp = 18)

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((18 * dp).toInt(), (18 * dp).toInt(), (18 * dp).toInt(), (18 * dp).toInt())
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT)
            background = GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(Color.WHITE)
            }
            elevation = 24 * dp
            clipToOutline = true
        }

        if (!imageUrl.isNullOrBlank()) {
            val img = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, (120 * dp).toInt()
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#ECECEF"))
            }
            card.addView(img)
            loadImageInto(img, imageUrl)
        }

        val inner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (18 * dp).toInt(), (18 * dp).toInt(), (18 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        inner.addView(ImageButton(activity).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.parseColor("#9AA0A6"))
            setBackgroundColor(Color.TRANSPARENT)
            val lp = LinearLayout.LayoutParams((28 * dp).toInt(), (28 * dp).toInt())
            lp.gravity = Gravity.END
            layoutParams = lp
            setOnClickListener {
                Dijji.trackPushEvent("in_app_dismissed", pushId = id)
                dialog.dismiss()
            }
        })
        if (title.isNotBlank()) inner.addView(sheetTitle(activity, title, 17f, (8 * dp).toInt()))
        if (body.isNotBlank())  inner.addView(sheetBody(activity, body, "#555555", (16 * dp).toInt()))
        if (!ctaText.isNullOrBlank()) {
            inner.addView(lightCta(activity, ctaText, accent) {
                Dijji.trackPushEvent("in_app_clicked", pushId = id)
                navigateDeepLink(activity, ctaUrl)
                dialog.dismiss()
            })
        }

        card.addView(inner)
        container.addView(scrollWrap(activity, card, cardW))
        dialog.setContentView(container)
        dialog.setOnCancelListener { Dijji.trackPushEvent("in_app_dismissed", pushId = id) }
        dialog.show()
        expandDialog(dialog)
        Dijji.trackPushEvent("in_app_shown", pushId = id)
    }

    private fun renderHero(activity: Activity, id: String, cfg: Map<String, Any?>) {
        val title = cfg["title"]?.toString().orEmpty()
        val body  = cfg["body"]?.toString().orEmpty()
        val ctaText = cfg["cta_text"]?.toString()
        val ctaUrl  = cfg["cta_url"]?.toString()
        val secondaryCta = cfg["secondary_cta_text"]?.toString()
        val imageUrl = cfg["image_url"]?.toString()
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7A8CFF.toInt())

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
                setTextColor(Color.parseColor("#999999"))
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
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7A8CFF.toInt())

        val dialog = BottomSheetDialog(activity)
        val dp = activity.resources.displayMetrics.density
        val pad = (24 * dp).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                val r = 16 * dp
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(Color.WHITE)   // .tpgm-sheet in the dashboard preview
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
            setTextColor(Color.parseColor("#111111"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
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
                // Exactly the dashboard preview's bands (playground.php):
                //   j<=6 #F08585   j<=8 #E6A24A   else #4ECB7E
                i <= 6 -> 0xFFF08585.toInt()
                i <= 8 -> 0xFFE6A24A.toInt()
                else   -> 0xFF4ECB7E.toInt()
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
            setTextColor(Color.parseColor("#999999"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        labelsRow.addView(TextView(activity).apply {
            text = highLabel
            setTextColor(Color.parseColor("#999999"))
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
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7A8CFF.toInt())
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
                setColor(Color.WHITE)   // .tpgm-sheet in the dashboard preview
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
            setTextColor(Color.parseColor("#111111"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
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
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                gravity = Gravity.CENTER
                // .tpgm-sheet emoji tile: 50x50 on #f1f1f4, radius 12
                background = GradientDrawable().apply {
                    cornerRadius = 12 * dp
                    setColor(Color.parseColor("#F1F1F4"))
                }
                val lp = LinearLayout.LayoutParams((50 * dp).toInt(), (50 * dp).toInt())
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
        val accent = parseColor(cfg["accent"]?.toString(), 0xFF7A8CFF.toInt())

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
                setColor(Color.parseColor("#15151C"))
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
                setTextColor(Color.parseColor("#999999"))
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
