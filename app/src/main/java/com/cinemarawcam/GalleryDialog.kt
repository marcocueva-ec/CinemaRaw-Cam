package com.cinemarawcam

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
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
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

data class RecordedClip(
    val uri: Uri,
    val name: String,
    val durationMs: Long,
    val isStill: Boolean = false
)

class GalleryDialog(
    private val context: Context,
    private val onClipsChanged: (List<RecordedClip>) -> Unit
) {
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun loadClips(callback: (List<RecordedClip>) -> Unit) {
        ioExecutor.execute {
            val list = mutableListOf<RecordedClip>()
            val projection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DURATION
            )
            val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
            } else {
                "${MediaStore.Video.Media.DATA} LIKE ?"
            }
            val args = arrayOf("%CinemaRawCam%")
            val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC"
            try {
                context.contentResolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    projection, selection, args, sortOrder
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                    val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: "Clip.MP4"
                        val dur = cursor.getLong(durCol)
                        val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                        list.add(RecordedClip(uri, name, dur, isStill = false))
                    }
                }
            } catch (_: Exception) {}
            mainHandler.post { callback(list) }
        }
    }

    fun loadStills(callback: (List<RecordedClip>) -> Unit) {
        ioExecutor.execute {
            val list = mutableListOf<RecordedClip>()
            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME
            )
            val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
            } else {
                "${MediaStore.Images.Media.DATA} LIKE ?"
            }
            val args = arrayOf("%CinemaRawCam%")
            val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
            try {
                context.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection, selection, args, sortOrder
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: "Still.PNG"
                        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                        list.add(RecordedClip(uri, name, 0L, isStill = true))
                    }
                }
            } catch (_: Exception) {}
            mainHandler.post { callback(list) }
        }
    }

    fun loadSquareThumbnail(uri: Uri, callback: (Bitmap?) -> Unit) {
        ioExecutor.execute {
            val bmp = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver.loadThumbnail(uri, Size(360, 360), null)
                } else {
                    val mmr = MediaMetadataRetriever()
                    mmr.setDataSource(context, uri)
                    val frame = mmr.frameAtTime
                    mmr.release()
                    frame
                }
            } catch (_: Exception) {
                try {
                    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                } catch (_: Exception) {
                    null
                }
            }
            mainHandler.post { callback(bmp) }
        }
    }

    fun show() {
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        var activeTabIsStills = false
        var currentVideos: List<RecordedClip> = emptyList()
        var currentStills: List<RecordedClip> = emptyList()

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#F506080C"))
        }

        val mainCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }

        lateinit var btnVidsTab: TextView
        lateinit var btnStillsTab: TextView

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val availW = (context.resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(420))
        val cols = (availW / dp(156)).coerceIn(3, 5)
        val grid = GridLayout(context).apply {
            columnCount = cols
            useDefaultMargins = false
        }
        scroll.addView(grid)

        val playerOverlay = FrameLayout(context).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        fun updateTabStyles() {
            btnVidsTab.text = "VIDS (${currentVideos.size})"
            btnStillsTab.text = "STILLS (${currentStills.size})"
            styleTabBtn(btnVidsTab, !activeTabIsStills)
            styleTabBtn(btnStillsTab, activeTabIsStills)
        }

        fun renderGrid(onRefresh: () -> Unit) {
            updateTabStyles()
            grid.removeAllViews()
            val items = if (activeTabIsStills) currentStills else currentVideos
            if (items.isEmpty()) {
                val empty = TextView(context).apply {
                    text = if (activeTabIsStills) "No hay stills PNG todav\u00EDa." else "No hay videos grabados todav\u00EDa."
                    setTextColor(Color.parseColor("#A1A1AA"))
                    typeface = Typeface.MONOSPACE
                    textSize = 13.5f
                    setPadding(dp(12), dp(36), dp(12), dp(12))
                }
                grid.addView(empty)
                return
            }

            val marginPx = dp(6)
            val cardSize = ((availW - cols * (marginPx * 2)) / cols).coerceAtLeast(dp(132))

            items.forEachIndexed { idx, clip ->
                val card = FrameLayout(context).apply {
                    layoutParams = GridLayout.LayoutParams().apply {
                        width = cardSize
                        height = cardSize
                        setMargins(marginPx, marginPx, marginPx, marginPx)
                    }
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#11161F"))
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(1), Color.parseColor("#4022D3EE"))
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
                loadSquareThumbnail(clip.uri) { bmp ->
                    if (bmp != null) thumb.setImageBitmap(bmp)
                }
                card.addView(thumb)

                val badge = TextView(context).apply {
                    text = if (clip.isStill) "PNG" else formatMs(clip.durationMs)
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(Color.parseColor("#67E8F9"))
                    setPadding(dp(7), dp(3), dp(7), dp(3))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#C8000000"))
                        cornerRadius = dp(6).toFloat()
                    }
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.END
                    ).apply { setMargins(dp(6), dp(6), dp(6), dp(6)) }
                }
                card.addView(badge)

                val nameLabel = TextView(context).apply {
                    text = clip.name
                    textSize = 9.5f
                    maxLines = 1
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#CC000000"))
                    setPadding(dp(7), dp(5), dp(7), dp(5))
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM
                    )
                }
                card.addView(nameLabel)

                card.setOnClickListener {
                    openFullscreenViewer(playerOverlay, items, idx) {
                        onRefresh()
                    }
                }
                grid.addView(card)
            }
        }

        fun refreshAll() {
            loadClips { vids ->
                currentVideos = vids
                onClipsChanged(vids)
                loadStills { stills ->
                    currentStills = stills
                    renderGrid { refreshAll() }
                }
            }
        }

        btnVidsTab = makePillButton("VIDS (0)", "#164E63", Color.parseColor("#67E8F9")) {
            activeTabIsStills = false
            renderGrid { refreshAll() }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(8)
            }
        }

        btnStillsTab = makePillButton("STILLS (0)", "#18181B", Color.WHITE) {
            activeTabIsStills = true
            renderGrid { refreshAll() }
        }

        val closeBtn = makePillButton("CERRAR  \u2715", "#27272A", Color.WHITE) { dialog.dismiss() }

        topBar.addView(btnVidsTab)
        topBar.addView(btnStillsTab)
        topBar.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        topBar.addView(closeBtn)

        mainCol.addView(topBar)
        mainCol.addView(scroll)
        root.addView(mainCol)
        root.addView(playerOverlay)

        refreshAll()
        dialog.setContentView(root)
        dialog.show()
    }

    private fun openFullscreenViewer(
        container: FrameLayout,
        items: List<RecordedClip>,
        startIndex: Int,
        onDeleted: () -> Unit
    ) {
        if (items.isEmpty()) return
        val idx = startIndex.coerceIn(0, items.lastIndex)
        val clip = items[idx]
        container.removeAllViews()
        container.visibility = View.VISIBLE

        var deleteArmed = false
        var hudVisible = true
        var activeVideoView: VideoView? = null

        val stage = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        if (clip.isStill) {
            val img = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
            }
            ioExecutor.execute {
                val bmp = try {
                    context.contentResolver.openInputStream(clip.uri)?.use { BitmapFactory.decodeStream(it) }
                } catch (_: Exception) { null }
                mainHandler.post { if (bmp != null) img.setImageBitmap(bmp) }
            }
            stage.addView(img)
        } else {
            val vv = VideoView(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
                setVideoURI(clip.uri)
            }
            activeVideoView = vv
            stage.addView(vv)
        }

        // Floating Top Bar (translucent overlay so media is 100% fullscreen)
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#99000000"))
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        val nameTv = TextView(context).apply {
            text = "${clip.name}   (${idx + 1}/${items.size})"
            setTextColor(Color.WHITE)
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closePlayerBtn = makePillButton("\u2715", "#3F3F46", Color.WHITE) {
            activeVideoView?.stopPlayback()
            container.visibility = View.GONE
        }.apply {
            textSize = 16f
            minimumWidth = dp(52)
        }
        topRow.addView(nameTv)
        topRow.addView(closePlayerBtn)
        stage.addView(topRow)

        // Floating Bottom Bar
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#A8000000"))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        val playIconView = PlayPauseIconView(context).apply {
            isPlayingIcon = true
            layoutParams = FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER)
        }
        val playBtn = FrameLayout(context).apply {
            visibility = if (clip.isStill) View.GONE else View.VISIBLE
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(48))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#3F3F46"))
                cornerRadius = dp(10).toFloat()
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
            visibility = if (clip.isStill) View.INVISIBLE else View.VISIBLE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(8); rightMargin = dp(8)
            }
        }

        val shareIconView = ShareIconView(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER)
        }
        val shareBtn = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(48))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0E7490"))
                cornerRadius = dp(10).toFloat()
            }
            addView(shareIconView)
            setOnClickListener {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = if (clip.isStill) "image/png" else "video/mp4"
                    putExtra(Intent.EXTRA_STREAM, clip.uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, "Compartir ${clip.name}"))
            }
        }

        val trashIconView = TrashIconView(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER)
        }
        val deleteBtnBg = GradientDrawable().apply {
            setColor(Color.parseColor("#27272A"))
            cornerRadius = dp(10).toFloat()
        }
        val resetDeleteArmed = Runnable {
            deleteArmed = false
            deleteBtnBg.setColor(Color.parseColor("#27272A"))
            trashIconView.iconColor = Color.parseColor("#F87171")
        }
        val deleteBtn = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(48))
            background = deleteBtnBg
            addView(trashIconView)
            setOnClickListener {
                if (!deleteArmed) {
                    deleteArmed = true
                    deleteBtnBg.setColor(Color.parseColor("#B91C1C"))
                    trashIconView.iconColor = Color.WHITE
                    Toast.makeText(context, "Pulsa de nuevo para borrar", Toast.LENGTH_SHORT).show()
                    mainHandler.removeCallbacks(resetDeleteArmed)
                    mainHandler.postDelayed(resetDeleteArmed, 3000L)
                } else {
                    mainHandler.removeCallbacks(resetDeleteArmed)
                    try {
                        activeVideoView?.stopPlayback()
                        context.contentResolver.delete(clip.uri, null, null)
                        Toast.makeText(context, "Eliminado: ${clip.name}", Toast.LENGTH_SHORT).show()
                        container.visibility = View.GONE
                        onDeleted()
                    } catch (_: Exception) {
                        Toast.makeText(context, "No se pudo borrar el archivo", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        bar.addView(playBtn)
        bar.addView(seekBar)
        bar.addView(shareBtn)
        bar.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(dp(10), 1) })
        bar.addView(deleteBtn)
        stage.addView(bar)
        container.addView(stage)

        // Swipe Left / Right to switch clips/stills + Tap to toggle HUD
        var downX = 0f
        stage.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> { downX = ev.x; true }
                MotionEvent.ACTION_UP -> {
                    val dx = ev.x - downX
                    if (abs(dx) > dp(52) && items.size > 1) {
                        activeVideoView?.stopPlayback()
                        val nextIdx = if (dx < 0) (idx + 1) % items.size else (idx - 1 + items.size) % items.size
                        openFullscreenViewer(container, items, nextIdx, onDeleted)
                    } else if (abs(dx) < dp(16)) {
                        hudVisible = !hudVisible
                        val vis = if (hudVisible) View.VISIBLE else View.GONE
                        topRow.visibility = vis
                        bar.visibility = vis
                    }
                    true
                }
                else -> false
            }
        }

        if (activeVideoView != null) {
            val vv = activeVideoView
            val progressTick = object : Runnable {
                override fun run() {
                    if (container.visibility == View.VISIBLE && vv.isPlaying) {
                        seekBar.progress = vv.currentPosition
                        mainHandler.postDelayed(this, 150)
                    }
                }
            }
            vv.setOnPreparedListener { mp ->
                seekBar.max = mp.duration.coerceAtLeast(1)
                mp.isLooping = true
                vv.start()
                playIconView.isPlayingIcon = true
                mainHandler.post(progressTick)
            }
            seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) vv.seekTo(progress)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
    }

    private fun styleTabBtn(tv: TextView, active: Boolean) {
        if (active) {
            tv.background = GradientDrawable().apply {
                setColor(Color.parseColor("#3806B6D4"))
                setStroke(dp(1), Color.parseColor("#CC22D3EE"))
                cornerRadius = dp(10).toFloat()
            }
            tv.setTextColor(Color.parseColor("#67E8F9"))
        } else {
            tv.background = GradientDrawable().apply {
                setColor(Color.parseColor("#18181B"))
                setStroke(dp(1), Color.parseColor("#26FFFFFF"))
                cornerRadius = dp(10).toFloat()
            }
            tv.setTextColor(Color.parseColor("#D4D4D8"))
        }
    }

    private fun makePillButton(label: String, bgHex: String, textColor: Int, onClick: (TextView) -> Unit): TextView {
        return TextView(context).apply {
            text = label
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(textColor)
            minimumHeight = dp(44)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(10).toFloat()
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
            color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2.4f * density; strokeCap = Paint.Cap.ROUND
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f; val cy = height / 2f; val s = minOf(width, height) * 0.30f
            val lx = cx - s * 0.82f; val rx = cx + s * 0.78f; val ty = cy - s * 0.90f; val by = cy + s * 0.90f
            val r = 3.6f * density
            canvas.drawLine(lx, cy, rx, ty, linePaint)
            canvas.drawLine(lx, cy, rx, by, linePaint)
            canvas.drawCircle(lx, cy, r, dotPaint)
            canvas.drawCircle(rx, ty, r, dotPaint)
            canvas.drawCircle(rx, by, r, dotPaint)
        }
    }

    private class TrashIconView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        var iconColor: Int = Color.parseColor("#F87171")
            set(value) { field = value; strokePaint.color = value; invalidate() }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F87171"); style = Paint.Style.STROKE
            strokeWidth = 2.2f * density; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        private val bodyPath = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat(); val h = height.toFloat(); val cx = w * 0.5f; val s = minOf(w, h) * 0.38f
            val handleW = s * 0.58f; val lidY = h * 0.5f - s * 0.55f; val handleTop = lidY - s * 0.35f
            canvas.drawRoundRect(RectF(cx - handleW * 0.5f, handleTop, cx + handleW * 0.5f, lidY), 2f * density, 2f * density, strokePaint)
            canvas.drawLine(cx - s * 0.92f, lidY, cx + s * 0.92f, lidY, strokePaint)
            val topHalfW = s * 0.72f; val botHalfW = s * 0.58f; val botY = h * 0.5f + s * 0.92f
            bodyPath.reset()
            bodyPath.moveTo(cx - topHalfW, lidY + 1.5f * density)
            bodyPath.lineTo(cx - botHalfW, botY); bodyPath.lineTo(cx + botHalfW, botY)
            bodyPath.lineTo(cx + topHalfW, lidY + 1.5f * density)
            canvas.drawPath(bodyPath, strokePaint)
            val ribTop = lidY + s * 0.36f; val ribBot = botY - s * 0.28f; val ribOffset = s * 0.28f
            canvas.drawLine(cx - ribOffset, ribTop, cx - ribOffset * 0.85f, ribBot, strokePaint)
            canvas.drawLine(cx, ribTop, cx, ribBot, strokePaint)
            canvas.drawLine(cx + ribOffset, ribTop, cx + ribOffset * 0.85f, ribBot, strokePaint)
        }
    }

    private class PlayPauseIconView(context: Context) : View(context) {
        var isPlayingIcon: Boolean = false
            set(value) { field = value; invalidate() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f; val cy = height / 2f; val h = minOf(width, height) * 0.68f
            if (isPlayingIcon) {
                val barW = h * 0.28f; val gap = h * 0.26f; val halfH = h * 0.46f; val r = barW * 0.28f
                canvas.drawRoundRect(RectF(cx - gap * 0.5f - barW, cy - halfH, cx - gap * 0.5f, cy + halfH), r, r, paint)
                canvas.drawRoundRect(RectF(cx + gap * 0.5f, cy - halfH, cx + gap * 0.5f + barW, cy + halfH), r, r, paint)
            } else {
                val halfH = h * 0.48f; val halfW = h * 0.42f
                path.reset(); path.moveTo(cx - halfW * 0.72f, cy - halfH)
                path.lineTo(cx + halfW * 1.05f, cy); path.lineTo(cx - halfW * 0.72f, cy + halfH)
                path.close(); canvas.drawPath(path, paint)
            }
        }
    }
}