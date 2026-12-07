package com.cinemarawcam

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

object ExternalStorageManager {

    private fun findChildDocId(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        targetName: String,
        wantDir: Boolean
    ): String? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        return try {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (c.moveToNext()) {
                    val name = c.getString(nameIdx) ?: continue
                    val mime = c.getString(mimeIdx) ?: ""
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    if (isDir == wantDir && name.equals(targetName, ignoreCase = true)) {
                        return c.getString(idIdx)
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun ensureDir(context: Context, treeUri: Uri, parentDocId: String, dirName: String): String? {
        findChildDocId(context, treeUri, parentDocId, dirName, wantDir = true)?.let { return it }
        return try {
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
            val created = DocumentsContract.createDocument(
                context.contentResolver,
                parentUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                dirName
            ) ?: return null
            DocumentsContract.getDocumentId(created)
        } catch (_: Exception) {
            null
        }
    }

    fun ensureSonyFolders(context: Context, treeUri: Uri): Pair<String?, String?> {
        val rootDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            return null to null
        }
        val dcimDocId = ensureDir(context, treeUri, rootDocId, "DCIM")
        val privateDocId = ensureDir(context, treeUri, rootDocId, "PRIVATE")
        val m4RootDocId = privateDocId?.let { ensureDir(context, treeUri, it, "M4ROOT") }
        val clipDocId = m4RootDocId?.let { ensureDir(context, treeUri, it, "CLIP") }
        return dcimDocId to clipDocId
    }

    fun benchmarkWriteSpeed(context: Context, treeUri: Uri): StorageSpeedInfo {
        var tempDocUri: Uri? = null
        return try {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            tempDocUri = DocumentsContract.createDocument(
                context.contentResolver,
                parentUri,
                "application/octet-stream",
                "_crcam_speedtest.tmp"
            )
            if (tempDocUri == null) {
                return StorageSpeedInfo(0f, 100, true, "NO VERIFICADA", "No se pudo medir velocidad")
            }

            val chunk = ByteArray(512 * 1024) { (it and 0xFF).toByte() }
            val totalChunks = 16 // 8 MB real write + fsync
            val startNs = System.nanoTime()
            context.contentResolver.openFileDescriptor(tempDocUri, "rw")?.use { pfd ->
                FileOutputStream(pfd.fileDescriptor).use { fos ->
                    for (i in 0 until totalChunks) {
                        fos.write(chunk)
                    }
                    fos.flush()
                }
                try { pfd.fileDescriptor.sync() } catch (_: Exception) {}
            }
            val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.01)
            val mbps = (8.0 / elapsedSec).toFloat()
            val mbpsStr = String.format(Locale.US, "%.0f MB/s", mbps)

            when {
                mbps >= 40f -> StorageSpeedInfo(
                    writeMBps = mbps,
                    maxSafeMbps = 200,
                    isLimiting = false,
                    badgeText = "R\u00C1PIDA \u00B7 $mbpsStr",
                    detailText = "Memoria r\u00E1pida ($mbpsStr): soporta 4K 10-bit hasta 200M"
                )
                mbps >= 26f -> StorageSpeedInfo(
                    writeMBps = mbps,
                    maxSafeMbps = 150,
                    isLimiting = false,
                    badgeText = "\u00D3PTIMA \u00B7 $mbpsStr",
                    detailText = "Velocidad \u00F3ptima ($mbpsStr): recomendada hasta 150M"
                )
                mbps >= 16f -> StorageSpeedInfo(
                    writeMBps = mbps,
                    maxSafeMbps = 100,
                    isLimiting = true,
                    badgeText = "LIMITANTE \u00B7 $mbpsStr",
                    detailText = "Memoria limitante ($mbpsStr): tope seguro 100M"
                )
                else -> StorageSpeedInfo(
                    writeMBps = mbps,
                    maxSafeMbps = 50,
                    isLimiting = true,
                    badgeText = "LENTA \u00B7 $mbpsStr",
                    detailText = "Memoria lenta ($mbpsStr): limita a 50M para evitar drops"
                )
            }
        } catch (_: Exception) {
            StorageSpeedInfo(0f, 100, true, "SIN TEST", "No se pudo verificar velocidad USB/SD")
        } finally {
            tempDocUri?.let {
                try { DocumentsContract.deleteDocument(context.contentResolver, it) } catch (_: Exception) {}
            }
        }
    }

    fun getExternalFreeGb(context: Context, treeUri: Uri): Int? {
        return try {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            context.contentResolver.openFileDescriptor(rootUri, "r")?.use { pfd ->
                val stat = Os.fstatvfs(pfd.fileDescriptor)
                ((stat.f_bavail * stat.f_frsize) / (1024L * 1024L * 1024L)).toInt()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun createExternalClipTarget(
        context: Context,
        treeUri: Uri,
        mp4FileName: String
    ): Pair<Uri, ParcelFileDescriptor>? {
        return try {
            val (_, clipDocId) = ensureSonyFolders(context, treeUri)
            val targetDirId = clipDocId ?: return null
            val dirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, targetDirId)
            val fileUri = DocumentsContract.createDocument(
                context.contentResolver,
                dirUri,
                "video/mp4",
                mp4FileName
            ) ?: return null
            val pfd = context.contentResolver.openFileDescriptor(fileUri, "rw") ?: return null
            fileUri to pfd
        } catch (_: Exception) {
            null
        }
    }

    fun writeSonyXmlSidecar(
        context: Context,
        treeUri: Uri,
        xmlFileName: String,
        xmlContent: String
    ): Boolean {
        return try {
            val (_, clipDocId) = ensureSonyFolders(context, treeUri)
            val targetDirId = clipDocId ?: return false
            val dirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, targetDirId)
            val xmlUri = DocumentsContract.createDocument(
                context.contentResolver,
                dirUri,
                "application/xml",
                xmlFileName
            ) ?: return false
            context.contentResolver.openOutputStream(xmlUri, "wt")?.use { os ->
                os.write(xmlContent.toByteArray(StandardCharsets.UTF_8))
                os.flush()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun saveExternalStillPng(
        context: Context,
        treeUri: Uri,
        pngFileName: String,
        bitmap: Bitmap
    ): Uri? {
        return try {
            val (dcimDocId, _) = ensureSonyFolders(context, treeUri)
            val targetDirId = dcimDocId ?: return null
            val dirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, targetDirId)
            val pngUri = DocumentsContract.createDocument(
                context.contentResolver,
                dirUri,
                "image/png",
                pngFileName
            ) ?: return null
            context.contentResolver.openOutputStream(pngUri, "wt")?.use { os ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, os)
                os.flush()
            }
            pngUri
        } catch (_: Exception) {
            null
        }
    }

    fun listExternalMedia(context: Context, treeUri: Uri): List<GalleryItem> {
        val out = mutableListOf<GalleryItem>()
        try {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val privateId = findChildDocId(context, treeUri, rootDocId, "PRIVATE", wantDir = true)
            val m4RootId = privateId?.let { findChildDocId(context, treeUri, it, "M4ROOT", wantDir = true) }
            val clipId = m4RootId?.let { findChildDocId(context, treeUri, it, "CLIP", wantDir = true) }
            if (clipId != null) {
                queryFolderItems(context, treeUri, clipId, MediaKind.VIDEO, ".mp4", out)
            }
            val dcimId = findChildDocId(context, treeUri, rootDocId, "DCIM", wantDir = true)
            if (dcimId != null) {
                queryFolderItems(context, treeUri, dcimId, MediaKind.STILL, ".png", out)
            }
        } catch (_: Exception) {}
        return out.sortedByDescending { it.dateAddedSec }
    }

    private fun queryFolderItems(
        context: Context,
        treeUri: Uri,
        folderDocId: String,
        kind: MediaKind,
        extLower: String,
        dest: MutableList<GalleryItem>
    ) {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, folderDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        try {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val modIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                while (c.moveToNext()) {
                    val name = c.getString(nameIdx) ?: continue
                    if (!name.lowercase(Locale.US).endsWith(extLower)) continue
                    val docId = c.getString(idIdx) ?: continue
                    val modSec = if (modIdx >= 0) c.getLong(modIdx) / 1000L else 0L
                    val itemUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    dest.add(
                        GalleryItem(
                            uri = itemUri,
                            name = name,
                            kind = kind,
                            durationMs = 0L,
                            isExternal = true,
                            dateAddedSec = modSec
                        )
                    )
                }
            }
        } catch (_: Exception) {}
    }

    fun readSonyXmlForVideo(context: Context, treeUri: Uri, mp4FileName: String): String? {
        return try {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val privateId = findChildDocId(context, treeUri, rootDocId, "PRIVATE", wantDir = true) ?: return null
            val m4RootId = findChildDocId(context, treeUri, privateId, "M4ROOT", wantDir = true) ?: return null
            val clipId = findChildDocId(context, treeUri, m4RootId, "CLIP", wantDir = true) ?: return null
            val xmlName = ClipNaming.buildSonyXmlName(mp4FileName)
            val xmlDocId = findChildDocId(context, treeUri, clipId, xmlName, wantDir = false) ?: return null
            val xmlUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, xmlDocId)
            context.contentResolver.openInputStream(xmlUri)?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }
        } catch (_: Exception) {
            null
        }
    }

    fun deleteExternalItem(context: Context, treeUri: Uri?, item: GalleryItem): Boolean {
        val ok = try {
            DocumentsContract.deleteDocument(context.contentResolver, item.uri)
        } catch (_: Exception) {
            false
        }
        if (ok && item.kind == MediaKind.VIDEO && treeUri != null) {
            try {
                val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
                val privateId = findChildDocId(context, treeUri, rootDocId, "PRIVATE", wantDir = true)
                val m4RootId = privateId?.let { findChildDocId(context, treeUri, it, "M4ROOT", wantDir = true) }
                val clipId = m4RootId?.let { findChildDocId(context, treeUri, it, "CLIP", wantDir = true) }
                val xmlName = ClipNaming.buildSonyXmlName(item.name)
                val xmlDocId = clipId?.let { findChildDocId(context, treeUri, it, xmlName, wantDir = false) }
                if (xmlDocId != null) {
                    val xmlUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, xmlDocId)
                    DocumentsContract.deleteDocument(context.contentResolver, xmlUri)
                }
            } catch (_: Exception) {}
        }
        return ok
    }
}