package com.cinemarawcam

import android.app.Dialog
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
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

data class RecordedClip(
    val uri: Uri,
    val name: String,
    val durationMs: Long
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
                    projection,
                    selection,
                    args,
                    sortOrder
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                    val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: "Clip.MP4"
                        val dur = cursor.getLong(durCol)
                        val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                        list.add(RecordedClip(uri, name, dur))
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
                null
            }
            mainHandler.post { callback(bmp) }
        }
    }

    fun show() {
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#EC08080A"))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        val mainCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top Bar
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        val titleTv = TextView(context).apply {
            text = "GALER\u00CDA \u00B7 CINEMARAW CAM"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = makePillButton("CERRAR  \u2715", "#27272A", Color.WHITE) { dialog.dismiss() }
        topBar.addView(titleTv)
        topBar.addView(closeBtn)
        mainCol.addView(topBar)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val availW = (context.resources.displayMetrics.widthPixels - dp(36)).coerceAtLeast(dp(420))
        val cols = (availW / dp(156)).coerceIn(3, 5)
        val grid = GridLayout(context).apply {
            columnCount = cols
            useDefaultMargins = false
        }
        scroll.addView(grid)
        mainCol.addView(scroll)
        root.addView(mainCol)

        // Player Overlay container
        val playerOverlay = FrameLayout(context).apply {
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#F7050507"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(playerOverlay)

        fun populateGrid() {
            grid.removeAllViews()
            loadClips { clips ->
                onClipsChanged(clips)
                titleTv.text = "GALER\u00CDA \u00B7 CINEMARAW CAM (${clips.size} clips)"
                if (clips.isEmpty()) {
                    val empty = TextView(context).apply {
                        text = "No hay clips grabados todav\u00EDa en DCIM/CinemaRawCam."
                        setTextColor(Color.parseColor("#A1A1AA"))
                        typeface = Typeface.MONOSPACE
                        textSize = 14f
                        setPadding(dp(12), dp(36), dp(12), dp(12))
                    }
                    grid.addView(empty)
                    return@loadClips
                }

                val marginPx = dp(6)
                val cardSize = ((availW - cols * (marginPx * 2)) / cols).coerceAtLeast(dp(132))

                for (clip in clips) {
                    val card = FrameLayout(context).apply {
                        layoutParams = GridLayout.LayoutParams().apply {
                            width = cardSize
                            height = cardSize
                            setMargins(marginPx, marginPx, marginPx, marginPx)
                        }
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#18181B"))
                            cornerRadius = dp(12).toFloat()
                            setStroke(dp(1), Color.parseColor("#38FFFFFF"))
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

                    val durLabel = TextView(context).apply {
                        text = formatMs(clip.durationMs)
                        textSize = 11f
                        typeface = Typeface.MONOSPACE
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(Color.WHITE)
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
                    card.addView(durLabel)

                    val nameLabel = TextView(context).apply {
                        text = clip.name
                        textSize = 10f
                        maxLines = 1
                        typeface = Typeface.MONOSPACE
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(Color.parseColor("#F59E0B"))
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
                        openPlayer(playerOverlay, clip) {
                            populateGrid()
                        }
                    }
                    grid.addView(card)
                }
            }
        }

        populateGrid()
        dialog.setContentView(root)
        dialog.show()
    }

    private fun openPlayer(container: FrameLayout, clip: RecordedClip, onDeleted: () -> Unit) {
        container.removeAllViews()
        container.visibility = View.VISIBLE

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        var deleteArmed = false

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(8))
        }
        val nameTv = TextView(context).apply {
            text = clip.name
            setTextColor(Color.WHITE)
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val videoHolder = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val videoView = VideoView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
            setVideoURI(clip.uri)
        }
        videoHolder.addView(videoView)

        val closePlayerBtn = makePillButton("\u2715", "#27272A", Color.WHITE) {
            videoView.stopPlayback()
            container.visibility = View.GONE
        }.apply {
            textSize = 16f
            minimumWidth = dp(54)
        }

        topRow.addView(nameTv)
        topRow.addView(closePlayerBtn)
        col.addView(topRow)
        col.addView(videoHolder)

        // Bottom Controls Bar: Play/Pause, SeekBar, Share Icon, Trash Icon
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(10), dp(8), dp(6))
        }

        val playIconView = PlayPauseIconView(context).apply {
            isPlayingIcon = true
            layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
        }
        val playBtn = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(60), dp(50))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#3F3F46"))
                cornerRadius = dp(10).toFloat()
            }
            addView(playIconView)
            setOnClickListener {
                if (videoView.isPlaying) {
                    videoView.pause()
                    playIconView.isPlayingIcon = false
                } else {
                    videoView.start()
                    playIconView.isPlayingIcon = true
                }
            }
        }

        val seekBar = SeekBar(context).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(8)
                rightMargin = dp(8)
            }
        }

        // Classic 3-node Share Icon button
        val shareIconView = ShareIconView(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
        }
        val shareBtn = FrameLayout(context).apply {
            contentDescription = "Compartir"
            layoutParams = LinearLayout.LayoutParams(dp(60), dp(50))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B45309"))
                cornerRadius = dp(10).toFloat()
            }
            addView(shareIconView)
            setOnClickListener {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "video/mp4"
                    putExtra(Intent.EXTRA_STREAM, clip.uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, "Compartir ${clip.name}"))
            }
        }

        // Classic Trash Can Icon button (2-tap safety: 1st tap arms red, 2nd tap deletes)
        val trashIconView = TrashIconView(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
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
            contentDescription = "Borrar"
            layoutParams = LinearLayout.LayoutParams(dp(60), dp(50))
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
                        videoView.stopPlayback()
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
        col.addView(bar)

        container.addView(col)

        val progressTick = object : Runnable {
            override fun run() {
                if (container.visibility == View.VISIBLE && videoView.isPlaying) {
                    seekBar.progress = videoView.currentPosition
                    mainHandler.postDelayed(this, 150)
                }
            }
        }

        videoView.setOnPreparedListener { mp ->
            seekBar.max = mp.duration.coerceAtLeast(1)
            mp.isLooping = true
            videoView.start()
            playIconView.isPlayingIcon = true
            mainHandler.post(progressTick)
        }

        videoHolder.setOnClickListener { playBtn.performClick() }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) videoView.seekTo(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun makePillButton(label: String, bgHex: String, textColor: Int, onClick: (TextView) -> Unit): TextView {
        return TextView(context).apply {
            text = label
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(textColor)
            minimumHeight = dp(46)
            setPadding(dp(16), dp(10), dp(16), dp(10))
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
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * density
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
            val r = 3.6f * density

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
            strokeWidth = 2.2f * density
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

            // Top handle
            val handleW = s * 0.58f
            val lidY = h * 0.5f - s * 0.55f
            val handleTop = lidY - s * 0.35f
            canvas.drawRoundRect(
                RectF(cx - handleW * 0.5f, handleTop, cx + handleW * 0.5f, lidY),
                2f * density, 2f * density, strokePaint
            )

            // Lid line
            canvas.drawLine(cx - s * 0.92f, lidY, cx + s * 0.92f, lidY, strokePaint)

            // Can trapezoid body
            val topHalfW = s * 0.72f
            val botHalfW = s * 0.58f
            val botY = h * 0.5f + s * 0.92f
            bodyPath.reset()
            bodyPath.moveTo(cx - topHalfW, lidY + 1.5f * density)
            bodyPath.lineTo(cx - botHalfW, botY)
            bodyPath.lineTo(cx + botHalfW, botY)
            bodyPath.lineTo(cx + topHalfW, lidY + 1.5f * density)
            canvas.drawPath(bodyPath, strokePaint)

            // Inner vertical ribs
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