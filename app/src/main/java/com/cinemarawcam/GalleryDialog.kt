package com.cinemarawcam

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.Dialog
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

class GalleryDialog(
    private val context: Context,
    private val externalTreeUriProvider: () -> Uri?,
    private val onItemsChanged: (List<GalleryItem>) -> Unit
) {
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val softInterpolator = DecelerateInterpolator(1.6f)

    // Bounded 12 MB thumbnail cache to prevent OOM when scrolling many 4K clips
    private val thumbCache = object : LruCache<String, Bitmap>(12 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private fun downscaleBitmap(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxDim && h <= maxDim) return src
        val scale = maxDim.toFloat() / max(w, h).coerceAtLeast(1).toFloat()
        val nw = (w * scale).roundToInt().coerceAtLeast(1)
        val nh = (h * scale).roundToInt().coerceAtLeast(1)
        return try {
            val scaled = Bitmap.createScaledBitmap(src, nw, nh, true)
            if (scaled !== src) src.recycle()
            scaled
        } catch (_: Throwable) {
            src
        }
    }

    fun loadAllItems(callback: (List<GalleryItem>) -> Unit) {
        ioExecutor.execute {
            val all = mutableListOf<GalleryItem>()

            // 1. Internal Videos (DCIM/CinemaRawCam)
            val vidProj = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.DATE_ADDED
            )
            val vidSel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
            } else {
                "${MediaStore.Video.Media.DATA} LIKE ?"
            }
            try {
                context.contentResolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    vidProj,
                    vidSel,
                    arrayOf("%CinemaRawCam%"),
                    "${MediaStore.Video.Media.DATE_ADDED} DESC"
                )?.use { c ->
                    val idCol = c.getColumnIndex(MediaStore.Video.Media._ID)
                    val nameCol = c.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                    val durCol = c.getColumnIndex(MediaStore.Video.Media.DURATION)
                    val dateCol = c.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)
                    if (idCol >= 0) {
                        while (c.moveToNext()) {
                            val id = c.getLong(idCol)
                            val name = if (nameCol >= 0) (c.getString(nameCol) ?: "Clip.MP4") else "Clip.MP4"
                            val dur = if (durCol >= 0) c.getLong(durCol) else 0L
                            val added = if (dateCol >= 0) c.getLong(dateCol) else 0L
                            val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                            all.add(GalleryItem(uri, name, MediaKind.VIDEO, dur, isExternal = false, dateAddedSec = added))
                        }
                    }
                }
            } catch (_: Throwable) {}

            // 2. Internal Stills PNG (DCIM/CinemaRawCam/Stills)
            val imgProj = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_ADDED
            )
            val imgSel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
            } else {
                "${MediaStore.Images.Media.DATA} LIKE ?"
            }
            try {
                context.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    imgProj,
                    imgSel,
                    arrayOf("%CinemaRawCam%"),
                    "${MediaStore.Images.Media.DATE_ADDED} DESC"
                )?.use { c ->
                    val idCol = c.getColumnIndex(MediaStore.Images.Media._ID)
                    val nameCol = c.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                    val dateCol = c.getColumnIndex(MediaStore.Images.Media.DATE_ADDED)
                    if (idCol >= 0) {
                        while (c.moveToNext()) {
                            val id = c.getLong(idCol)
                            val name = if (nameCol >= 0) (c.getString(nameCol) ?: "STILL.PNG") else "STILL.PNG"
                            val added = if (dateCol >= 0) c.getLong(dateCol) else 0L
                            val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                            all.add(GalleryItem(uri, name, MediaKind.STILL, 0L, isExternal = false, dateAddedSec = added))
                        }
                    }
                }
            } catch (_: Throwable) {}

            // 3. External Memory (PRIVATE/M4ROOT/CLIP + DCIM)
            try {
                externalTreeUriProvider()?.let { treeUri ->
                    all.addAll(ExternalStorageManager.listExternalMedia(context, treeUri))
                }
            } catch (_: Throwable) {}

            val sorted = all.sortedByDescending { it.dateAddedSec }
            mainHandler.post { callback(sorted) }
        }
    }

    fun loadSquareThumbnail(item: GalleryItem, callback: (Bitmap?) -> Unit) {
        val cacheKey = item.uri.toString()
        val cached = thumbCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            callback(cached)
            return
        }

        ioExecutor.execute {
            val bmp = try {
                val raw = if (item.kind == MediaKind.STILL) {
                    decodeSampledBitmap(item.uri, 320, 320, rgb565 = true)
                } else {
                    var thumb: Bitmap? = null
                    if (!item.isExternal && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        thumb = try {
                            context.contentResolver.loadThumbnail(item.uri, Size(320, 320), null)
                        } catch (_: Throwable) {
                            null
                        }
                    }
                    if (thumb == null) {
                        val mmr = MediaMetadataRetriever()
                        try {
                            context.contentResolver.openFileDescriptor(item.uri, "r")?.use { pfd ->
                                mmr.setDataSource(pfd.fileDescriptor)
                                thumb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                                    mmr.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 320)
                                } else {
                                    mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                                }
                            }
                        } catch (_: Throwable) {
                        } finally {
                            try { mmr.release() } catch (_: Throwable) {}
                        }
                    }
                    thumb
                }
                raw?.let { downscaleBitmap(it, 320) }
            } catch (_: Throwable) {
                null
            }

            if (bmp != null && !bmp.isRecycled) {
                thumbCache.put(cacheKey, bmp)
            }
            mainHandler.post { callback(bmp) }
        }
    }

    private fun decodeSampledBitmap(uri: Uri, reqW: Int, reqH: Int, rgb565: Boolean = false): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            if (opts.outHeight > reqH || opts.outWidth > reqW) {
                val halfH = opts.outHeight / 2
                val halfW = opts.outWidth / 2
                while ((halfH / sample) >= reqH && (halfW / sample) >= reqW) {
                    sample *= 2
                }
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample.coerceAtLeast(1)
                if (rgb565) inPreferredConfig = Bitmap.Config.RGB_565
            }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
        } catch (_: Throwable) {
            null
        }
    }

    fun show(initialKind: MediaKind = MediaKind.VIDEO) {
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        try {
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        } catch (_: Throwable) {}

        var activeTab = initialKind
        var cachedAll: List<GalleryItem> = emptyList()

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#F207080B"))
            alpha = 0f
        }

        val mainCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top Bar with VIDS / STILLS Tabs
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }

        val titleTv = TextView(context).apply {
            text = "GALER\u00CDA"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, dp(12), 0)
        }

        lateinit var btnTabVids: TextView
        lateinit var btnTabStills: TextView

        val tabWrap = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val availW = (context.resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(420))
        val cols = (availW / dp(154)).coerceIn(3, 5)
        val grid = GridLayout(context).apply {
            columnCount = cols
            useDefaultMargins = false
        }
        scroll.addView(grid)

        // Fullscreen Viewer Overlay (zero margins, edge-to-edge)
        val viewerOverlay = FrameLayout(context).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        fun updateTabStyles() {
            val vidCount = cachedAll.count { it.kind == MediaKind.VIDEO }
            val stillCount = cachedAll.count { it.kind == MediaKind.STILL }
            btnTabVids.text = "VIDS ($vidCount)"
            btnTabStills.text = "STILLS ($stillCount)"
            styleTabButton(btnTabVids, activeTab == MediaKind.VIDEO)
            styleTabButton(btnTabStills, activeTab == MediaKind.STILL)
        }

        lateinit var renderGrid: () -> Unit

        fun reloadAll() {
            loadAllItems { items ->
                if (!dialog.isShowing) return@loadAllItems
                cachedAll = items
                onItemsChanged(items)
                updateTabStyles()
                renderGrid()
            }
        }

        renderGrid = {
            grid.removeAllViews()
            val filtered = cachedAll.filter { it.kind == activeTab }.take(80)
            if (filtered.isEmpty()) {
                val msg = if (activeTab == MediaKind.VIDEO) {
                    "No hay videos grabados todav\u00EDa."
                } else {
                    "No hay stills PNG capturados todav\u00EDa."
                }
                grid.addView(TextView(context).apply {
                    text = msg
                    setTextColor(Color.parseColor("#A1A1AA"))
                    typeface = Typeface.MONOSPACE
                    textSize = 13f
                    setPadding(dp(12), dp(36), dp(12), dp(12))
                })
            } else {
                val marginPx = dp(6)
                val cardSize = ((availW - cols * (marginPx * 2)) / cols).coerceAtLeast(dp(128))

                filtered.forEachIndexed { index, item ->
                    val card = FrameLayout(context).apply {
                        layoutParams = GridLayout.LayoutParams().apply {
                            width = cardSize
                            height = cardSize
                            setMargins(marginPx, marginPx, marginPx, marginPx)
                        }
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#141519"))
                            cornerRadius = dp(10).toFloat()
                            setStroke(dp(1), Color.parseColor(if (item.isExternal) "#6622D3EE" else "#33FFFFFF"))
                        }
                        clipToOutline = true
                    }

                    val thumb = ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                    loadSquareThumbnail(item) { bmp ->
                        if (bmp != null && !bmp.isRecycled && dialog.isShowing) {
                            thumb.setImageBitmap(bmp)
                        }
                    }
                    card.addView(thumb)

                    // Top-left storage badge
                    val badgeTxt = when {
                        item.isExternal && item.kind == MediaKind.VIDEO -> "EXT \u00B7 XML"
                        item.isExternal -> "EXT \u00B7 DCIM"
                        item.kind == MediaKind.STILL -> "PNG"
                        else -> "INT"
                    }
                    val srcBadge = TextView(context).apply {
                        text = badgeTxt
                        textSize = 9.5f
                        typeface = Typeface.MONOSPACE
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(Color.parseColor(if (item.isExternal) "#67E8F9" else "#E4E4E7"))
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(if (item.isExternal) "#CC083344" else "#C8000000"))
                            cornerRadius = dp(5).toFloat()
                        }
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.TOP or Gravity.START
                        ).apply { setMargins(dp(6), dp(6), dp(6), dp(6)) }
                    }
                    card.addView(srcBadge)

                    // Top-right duration badge for videos
                    if (item.kind == MediaKind.VIDEO && item.durationMs > 0L) {
                        val durLabel = TextView(context).apply {
                            text = formatMs(item.durationMs)
                            textSize = 10f
                            typeface = Typeface.MONOSPACE
                            setTypeface(typeface, Typeface.BOLD)
                            setTextColor(Color.WHITE)
                            setPadding(dp(6), dp(2), dp(6), dp(2))
                            background = GradientDrawable().apply {
                                setColor(Color.parseColor("#C8000000"))
                                cornerRadius = dp(5).toFloat()
                            }
                            layoutParams = FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                Gravity.TOP or Gravity.END
                            ).apply { setMargins(dp(6), dp(6), dp(6), dp(6)) }
                        }
                        card.addView(durLabel)
                    }

                    val nameLabel = TextView(context).apply {
                        text = item.name
                        textSize = 9.5f
                        maxLines = 1
                        typeface = Typeface.MONOSPACE
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(Color.parseColor("#67E8F9"))
                        setBackgroundColor(Color.parseColor("#CC000000"))
                        setPadding(dp(6), dp(4), dp(6), dp(4))
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.BOTTOM
                        )
                    }
                    card.addView(nameLabel)

                    card.setOnClickListener {
                        try {
                            openFullscreenViewer(viewerOverlay, filtered, index) {
                                reloadAll()
                            }
                        } catch (t: Throwable) {
                            Toast.makeText(context, "Error abriendo clip: ${t.javaClass.simpleName}", Toast.LENGTH_SHORT).show()
                        }
                    }
                    grid.addView(card)
                }
            }
        }

        btnTabVids = makeTabButton("VIDS (0)") {
            if (activeTab != MediaKind.VIDEO) {
                activeTab = MediaKind.VIDEO
                updateTabStyles()
                grid.alpha = 0f
                renderGrid()
                grid.animate().alpha(1f).setDuration(180L).setInterpolator(softInterpolator).start()
            }
        }
        btnTabStills = makeTabButton("STILLS (0)") {
            if (activeTab != MediaKind.STILL) {
                activeTab = MediaKind.STILL
                updateTabStyles()
                grid.alpha = 0f
                renderGrid()
                grid.animate().alpha(1f).setDuration(180L).setInterpolator(softInterpolator).start()
            }
        }
        tabWrap.addView(btnTabVids, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(8)
        })
        tabWrap.addView(btnTabStills)

        val closeBtn = makePillButton("CERRAR  \u2715", "#18181B", "#5522D3EE", Color.WHITE) {
            root.animate().alpha(0f).setDuration(160L).withEndAction {
                try { dialog.dismiss() } catch (_: Throwable) {}
            }.start()
        }

        topBar.addView(titleTv)
        topBar.addView(tabWrap)
        topBar.addView(closeBtn)
        mainCol.addView(topBar)
        mainCol.addView(scroll)

        root.addView(mainCol)
        root.addView(viewerOverlay)

        dialog.setContentView(root)
        dialog.show()

        root.animate().alpha(1f).setDuration(200L).setInterpolator(softInterpolator).start()
        reloadAll()
    }

    private fun openFullscreenViewer(
        container: FrameLayout,
        items: List<GalleryItem>,
        startIndex: Int,
        onItemsMutated: () -> Unit
    ) {
        if (items.isEmpty()) return
        container.removeAllViews()
        container.alpha = 0f
        container.scaleX = 0.98f
        container.scaleY = 0.98f
        container.visibility = View.VISIBLE
        container.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(210L)
            .setInterpolator(softInterpolator)
            .start()

        var currentIndex = startIndex.coerceIn(0, items.lastIndex)
        var controlsVisible = true
        var deleteArmed = false
        var activeVideoView: VideoView? = null
        var progressTick: Runnable? = null

        val stageHolder = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        container.addView(stageHolder)

        val topOverlay = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(16))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#D8050507"), Color.TRANSPARENT)
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        val nameTv = TextView(context).apply {
            setTextColor(Color.WHITE)
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            textSize = 13f
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val counterTv = TextView(context).apply {
            setTextColor(Color.parseColor("#67E8F9"))
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            textSize = 11.5f
            setPadding(dp(8), 0, dp(10), 0)
        }

        val btnXml = makePillButton("XML", "#CC083344", "#8822D3EE", Color.parseColor("#67E8F9")) {
            val item = items[currentIndex]
            val tree = externalTreeUriProvider() ?: return@makePillButton
            ioExecutor.execute {
                val xmlText = ExternalStorageManager.readSonyXmlForVideo(context, tree, item.name)
                mainHandler.post {
                    showXmlModal(container, ClipNaming.buildSonyXmlName(item.name), xmlText ?: "Archivo XML no encontrado.")
                }
            }
        }.apply {
            visibility = View.GONE
            minimumHeight = dp(38)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(8)
            }
        }

        fun closeViewerSmooth() {
            progressTick?.let { mainHandler.removeCallbacks(it) }
            try { activeVideoView?.stopPlayback() } catch (_: Throwable) {}
            container.animate()
                .alpha(0f)
                .scaleX(0.98f)
                .scaleY(0.98f)
                .setDuration(170L)
                .setInterpolator(softInterpolator)
                .withEndAction {
                    container.visibility = View.GONE
                    container.alpha = 1f
                    container.scaleX = 1f
                    container.scaleY = 1f
                    stageHolder.translationX = 0f
                    stageHolder.translationY = 0f
                    stageHolder.alpha = 1f
                }
                .start()
        }

        val closeViewerBtn = makePillButton("\u2715", "#B818181B", "#55FFFFFF", Color.WHITE) {
            closeViewerSmooth()
        }.apply {
            textSize = 15f
            minimumWidth = dp(46)
            minimumHeight = dp(38)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }

        topOverlay.addView(nameTv)
        topOverlay.addView(counterTv)
        topOverlay.addView(btnXml)
        topOverlay.addView(closeViewerBtn)
        container.addView(topOverlay)

        val bottomOverlay = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(18), dp(14), dp(10))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.parseColor("#E0050507"), Color.TRANSPARENT)
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        val playIconView = PlayPauseIconView(context).apply {
            isPlayingIcon = true
            layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        }
        val playBtn = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(44))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC18181B"))
                setStroke(dp(1), Color.parseColor("#6622D3EE"))
                cornerRadius = dp(9).toFloat()
            }
            addView(playIconView)
            setOnClickListener {
                val vv = activeVideoView ?: return@setOnClickListener
                if (vv.isPlaying) {
                    vv.pause()
                    playIconView.isPlayingIcon = false
                } else {
                    vv.start()
                    playIconView.isPlayingIcon = true
                }
            }
        }

        val seekBar = SeekBar(context).apply {
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(8)
                rightMargin = dp(8)
            }
        }

        val stillInfoTv = TextView(context).apply {
            text = "PNG \u00B7 DESLIZA \u2190 \u2192"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#A1A1AA"))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val shareIconView = ShareIconView(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        }
        val shareBtn = FrameLayout(context).apply {
            contentDescription = "Compartir"
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(44))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC0E7490"))
                setStroke(dp(1), Color.parseColor("#8822D3EE"))
                cornerRadius = dp(9).toFloat()
            }
            addView(shareIconView)
            setOnClickListener {
                try {
                    val item = items[currentIndex]
                    val mime = if (item.kind == MediaKind.VIDEO) "video/mp4" else "image/png"
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, item.uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(intent, "Compartir ${item.name}"))
                } catch (_: Throwable) {
                    Toast.makeText(context, "No se pudo abrir compartir", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val trashIconView = TrashIconView(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        }
        val deleteBtnBg = GradientDrawable().apply {
            setColor(Color.parseColor("#CC18181B"))
            setStroke(dp(1), Color.parseColor("#55EF4444"))
            cornerRadius = dp(9).toFloat()
        }
        val resetDeleteArmed = Runnable {
            deleteArmed = false
            deleteBtnBg.setColor(Color.parseColor("#CC18181B"))
            trashIconView.iconColor = Color.parseColor("#F87171")
        }
        val deleteBtn = FrameLayout(context).apply {
            contentDescription = "Borrar"
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(44))
            background = deleteBtnBg
            addView(trashIconView)
            setOnClickListener {
                val item = items[currentIndex]
                if (!deleteArmed) {
                    deleteArmed = true
                    deleteBtnBg.setColor(Color.parseColor("#B91C1C"))
                    trashIconView.iconColor = Color.WHITE
                    Toast.makeText(context, "Pulsa de nuevo para borrar", Toast.LENGTH_SHORT).show()
                    mainHandler.removeCallbacks(resetDeleteArmed)
                    mainHandler.postDelayed(resetDeleteArmed, 3000L)
                } else {
                    mainHandler.removeCallbacks(resetDeleteArmed)
                    progressTick?.let { mainHandler.removeCallbacks(it) }
                    try { activeVideoView?.stopPlayback() } catch (_: Throwable) {}
                    val deleted = if (item.isExternal) {
                        ExternalStorageManager.deleteExternalItem(context, externalTreeUriProvider(), item)
                    } else {
                        try { context.contentResolver.delete(item.uri, null, null) > 0 } catch (_: Throwable) { false }
                    }
                    if (deleted) {
                        thumbCache.remove(item.uri.toString())
                        Toast.makeText(context, "Eliminado: ${item.name}", Toast.LENGTH_SHORT).show()
                        closeViewerSmooth()
                        onItemsMutated()
                    } else {
                        Toast.makeText(context, "No se pudo borrar el archivo", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        bottomOverlay.addView(playBtn)
        bottomOverlay.addView(seekBar)
        bottomOverlay.addView(stillInfoTv)
        bottomOverlay.addView(shareBtn)
        bottomOverlay.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        bottomOverlay.addView(deleteBtn)
        container.addView(bottomOverlay)

        fun toggleOverlays() {
            controlsVisible = !controlsVisible
            val targetAlpha = if (controlsVisible) 1f else 0f
            topOverlay.animate().alpha(targetAlpha).setDuration(180L).setInterpolator(softInterpolator).start()
            bottomOverlay.animate().alpha(targetAlpha).setDuration(180L).setInterpolator(softInterpolator).start()
        }

        fun bindCurrentItem() {
            progressTick?.let { mainHandler.removeCallbacks(it) }
            try { activeVideoView?.stopPlayback() } catch (_: Throwable) {}
            activeVideoView = null
            stageHolder.removeAllViews()
            mainHandler.removeCallbacks(resetDeleteArmed)
            resetDeleteArmed.run()

            val item = items[currentIndex]
            nameTv.text = item.name
            counterTv.text = "${currentIndex + 1} / ${items.size}"
            btnXml.visibility = if (item.isExternal && item.kind == MediaKind.VIDEO) View.VISIBLE else View.GONE

            if (item.kind == MediaKind.VIDEO) {
                playBtn.visibility = View.VISIBLE
                seekBar.visibility = View.VISIBLE
                stillInfoTv.visibility = View.GONE

                val vv = VideoView(context).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        Gravity.CENTER
                    )
                    setOnErrorListener { _, _, _ ->
                        Toast.makeText(context, "No se pudo reproducir este clip", Toast.LENGTH_SHORT).show()
                        true
                    }
                    setVideoURI(item.uri)
                }
                activeVideoView = vv
                stageHolder.addView(vv)

                val tick = object : Runnable {
                    override fun run() {
                        if (container.visibility == View.VISIBLE && activeVideoView === vv && vv.isPlaying) {
                            seekBar.progress = vv.currentPosition
                            mainHandler.postDelayed(this, 140)
                        }
                    }
                }
                progressTick = tick

                vv.setOnPreparedListener { mp ->
                    seekBar.max = mp.duration.coerceAtLeast(1)
                    seekBar.progress = 0
                    mp.isLooping = true
                    vv.start()
                    playIconView.isPlayingIcon = true
                    mainHandler.post(tick)
                }
                seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (fromUser) vv.seekTo(progress)
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            } else {
                playBtn.visibility = View.GONE
                seekBar.visibility = View.GONE
                stillInfoTv.visibility = View.VISIBLE
                stillInfoTv.text = if (item.isExternal) "EXT \u00B7 DCIM \u00B7 PNG" else "INT \u00B7 STILL PNG"

                val img = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                stageHolder.addView(img)
                val targetUri = item.uri
                ioExecutor.execute {
                    val bmp = decodeSampledBitmap(targetUri, 1920, 1080, rgb565 = false)
                    mainHandler.post {
                        if (bmp != null && !bmp.isRecycled && currentIndex in items.indices && items[currentIndex].uri == targetUri) {
                            img.setImageBitmap(bmp)
                        }
                    }
                }
            }
        }

        var downX = 0f
        var downY = 0f
        var dragAxis = 0
        var isAnimatingSwitch = false

        fun switchItemGentle(direction: Int) {
            val nextIdx = currentIndex + direction
            if (nextIdx !in items.indices) {
                stageHolder.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(190L)
                    .setInterpolator(softInterpolator)
                    .start()
                return
            }
            isAnimatingSwitch = true
            val exitShift = if (direction > 0) -dp(44).toFloat() else dp(44).toFloat()
            val enterStart = if (direction > 0) dp(34).toFloat() else -dp(34).toFloat()

            stageHolder.animate()
                .translationX(exitShift)
                .alpha(0f)
                .setDuration(140L)
                .setInterpolator(softInterpolator)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        stageHolder.animate().setListener(null)
                        currentIndex = nextIdx
                        bindCurrentItem()
                        stageHolder.translationX = enterStart
                        stageHolder.alpha = 0f
                        stageHolder.animate()
                            .translationX(0f)
                            .alpha(1f)
                            .setDuration(210L)
                            .setInterpolator(softInterpolator)
                            .setListener(object : AnimatorListenerAdapter() {
                                override fun onAnimationEnd(animation: Animator) {
                                    stageHolder.animate().setListener(null)
                                    isAnimatingSwitch = false
                                }
                            })
                            .start()
                    }
                })
                .start()
        }

        stageHolder.setOnTouchListener { _, ev ->
            if (isAnimatingSwitch) return@setOnTouchListener true
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    dragAxis = 0
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (dragAxis == 0) {
                        if (abs(dx) > dp(14) && abs(dx) > abs(dy)) {
                            dragAxis = 1
                        } else if (dy > dp(16) && dy > abs(dx)) {
                            dragAxis = 2
                        }
                    }
                    if (dragAxis == 1) {
                        val dampedX = dx * 0.34f
                        stageHolder.translationX = dampedX
                        val frac = (abs(dx) / (stageHolder.width.coerceAtLeast(1) * 1.35f)).coerceIn(0f, 0.45f)
                        stageHolder.alpha = 1f - frac
                    } else if (dragAxis == 2) {
                        val dampedY = dy.coerceAtLeast(0f) * 0.36f
                        stageHolder.translationY = dampedY
                        val frac = (dy / (stageHolder.height.coerceAtLeast(1) * 1.15f)).coerceIn(0f, 0.50f)
                        container.alpha = 1f - frac
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    when (dragAxis) {
                        1 -> {
                            if (abs(dx) >= dp(54)) {
                                switchItemGentle(if (dx < 0f) +1 else -1)
                            } else {
                                stageHolder.animate().translationX(0f).alpha(1f)
                                    .setDuration(180L).setInterpolator(softInterpolator).start()
                            }
                        }
                        2 -> {
                            if (dy >= dp(82)) {
                                closeViewerSmooth()
                            } else {
                                stageHolder.animate().translationY(0f).setDuration(180L).setInterpolator(softInterpolator).start()
                                container.animate().alpha(1f).setDuration(180L).setInterpolator(softInterpolator).start()
                            }
                        }
                        else -> {
                            if (abs(dx) < dp(12) && abs(dy) < dp(12)) {
                                toggleOverlays()
                            }
                        }
                    }
                    dragAxis = 0
                    true
                }
                else -> false
            }
        }

        bindCurrentItem()
    }

    private fun showXmlModal(parent: FrameLayout, title: String, xmlText: String) {
        val modal = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#E6050608"))
            isClickable = true
            isFocusable = true
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setPadding(dp(24), dp(18), dp(24), dp(18))
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#111318"))
                setStroke(dp(1), Color.parseColor("#8822D3EE"))
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val hdr = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        hdr.addView(TextView(context).apply {
            text = "SONY XML \u00B7 $title"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        hdr.addView(makePillButton("CERRAR  \u2715", "#18181B", "#6622D3EE", Color.WHITE) {
            modal.animate().alpha(0f).setDuration(150L).withEndAction {
                parent.removeView(modal)
            }.start()
        })
        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        scroll.addView(TextView(context).apply {
            text = xmlText
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E4E4E7"))
        })
        box.addView(hdr)
        box.addView(scroll)
        modal.addView(box)
        parent.addView(modal)
        modal.animate().alpha(1f).setDuration(180L).setInterpolator(softInterpolator).start()
    }

    private fun makeTabButton(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minimumHeight = dp(40)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { onClick() }
        }
    }

    private fun styleTabButton(tv: TextView, active: Boolean) {
        if (active) {
            tv.setTextColor(Color.parseColor("#67E8F9"))
            tv.background = GradientDrawable().apply {
                setColor(Color.parseColor("#3806B6D4"))
                setStroke(dp(1), Color.parseColor("#CC22D3EE"))
                cornerRadius = dp(9).toFloat()
            }
        } else {
            tv.setTextColor(Color.parseColor("#A1A1AA"))
            tv.background = GradientDrawable().apply {
                setColor(Color.parseColor("#C8141519"))
                setStroke(dp(1), Color.parseColor("#26FFFFFF"))
                cornerRadius = dp(9).toFloat()
            }
        }
    }

    private fun makePillButton(
        label: String,
        bgHex: String,
        strokeHex: String,
        textColor: Int,
        onClick: (TextView) -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(textColor)
            minimumHeight = dp(40)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                setStroke(dp(1), Color.parseColor(strokeHex))
                cornerRadius = dp(9).toFloat()
            }
            setOnClickListener { onClick(this) }
        }
    }

    private fun formatMs(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        return String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60)
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    private class ShareIconView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val s = minOf(width, height) * 0.30f
            val lx = cx - s * 0.82f
            val ly = cy
            val rx = cx + s * 0.78f
            val ty = cy - s * 0.90f
            val by = cy + s * 0.90f
            val r = 3.2f * density

            canvas.drawLine(lx, ly, rx, ty, linePaint)
            canvas.drawLine(lx, ly, rx, by, linePaint)
            canvas.drawCircle(lx, ly, r, dotPaint)
            canvas.drawCircle(rx, ty, r, dotPaint)
            canvas.drawCircle(rx, by, r, dotPaint)
        }
    }

    private class TrashIconView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        var iconColor: Int = Color.parseColor("#F87171")
            set(value) {
                field = value
                strokePaint.color = value
                invalidate()
            }

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F87171")
            style = Paint.Style.STROKE
            strokeWidth = 2.0f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val bodyPath = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w * 0.5f
            val s = minOf(w, h) * 0.38f

            val handleW = s * 0.58f
            val lidY = h * 0.5f - s * 0.55f
            val handleTop = lidY - s * 0.35f
            canvas.drawRoundRect(
                RectF(cx - handleW * 0.5f, handleTop, cx + handleW * 0.5f, lidY),
                2f * density, 2f * density, strokePaint
            )
            canvas.drawLine(cx - s * 0.92f, lidY, cx + s * 0.92f, lidY, strokePaint)

            val topHalfW = s * 0.72f
            val botHalfW = s * 0.58f
            val botY = h * 0.5f + s * 0.92f
            bodyPath.reset()
            bodyPath.moveTo(cx - topHalfW, lidY + 1.5f * density)
            bodyPath.lineTo(cx - botHalfW, botY)
            bodyPath.lineTo(cx + botHalfW, botY)
            bodyPath.lineTo(cx + topHalfW, lidY + 1.5f * density)
            canvas.drawPath(bodyPath, strokePaint)

            val ribTop = lidY + s * 0.36f
            val ribBot = botY - s * 0.28f
            val ribOffset = s * 0.28f
            canvas.drawLine(cx - ribOffset, ribTop, cx - ribOffset * 0.85f, ribBot, strokePaint)
            canvas.drawLine(cx, ribTop, cx, ribBot, strokePaint)
            canvas.drawLine(cx + ribOffset, ribTop, cx + ribOffset * 0.85f, ribBot, strokePaint)
        }
    }

    private class PlayPauseIconView(context: Context) : View(context) {
        var isPlayingIcon: Boolean = false
            set(value) {
                field = value
                invalidate()
            }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val h = minOf(width, height) * 0.68f
            if (isPlayingIcon) {
                val barW = h * 0.28f
                val gap = h * 0.26f
                val halfH = h * 0.46f
                val r = barW * 0.28f
                canvas.drawRoundRect(
                    RectF(cx - gap * 0.5f - barW, cy - halfH, cx - gap * 0.5f, cy + halfH),
                    r, r, paint
                )
                canvas.drawRoundRect(
                    RectF(cx + gap * 0.5f, cy - halfH, cx + gap * 0.5f + barW, cy + halfH),
                    r, r, paint
                )
            } else {
                val halfH = h * 0.48f
                val halfW = h * 0.42f
                path.reset()
                path.moveTo(cx - halfW * 0.72f, cy - halfH)
                path.lineTo(cx + halfW * 1.05f, cy)
                path.lineTo(cx - halfW * 0.72f, cy + halfH)
                path.close()
                canvas.drawPath(path, paint)
            }
        }
    }
}