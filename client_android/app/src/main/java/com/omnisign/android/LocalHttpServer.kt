package com.omnisign.android

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.URLDecoder

/**
 * Mini serveur HTTP local sur 127.0.0.1:8080 (équivalent du serveur HTTP de sync-engine.js).
 * Sert les fichiers synchronisés depuis filesDir (playlist.json, media/, etc.)
 * avec repli sur les assets embarqués (player.html, img/splashscreen.png),
 * et gère les requêtes HTTP Range (206 Partial Content) pour la lecture vidéo.
 */
class LocalHttpServer(private val context: Context, port: Int = 8080) : NanoHTTPD("127.0.0.1", port) {

    private val mimeTypes = mapOf(
        ".html" to "text/html; charset=utf-8",
        ".js" to "application/javascript; charset=utf-8",
        ".css" to "text/css; charset=utf-8",
        ".json" to "application/json; charset=utf-8",
        ".png" to "image/png",
        ".jpg" to "image/jpeg",
        ".jpeg" to "image/jpeg",
        ".gif" to "image/gif",
        ".webp" to "image/webp",
        ".svg" to "image/svg+xml",
        ".mp4" to "video/mp4",
        ".webm" to "video/webm",
        ".ogg" to "video/ogg",
        ".mp3" to "audio/mpeg",
        ".wav" to "audio/wav",
        ".woff" to "font/woff",
        ".woff2" to "font/woff2"
    )

    override fun serve(session: IHTTPSession): Response {
        var safeUri = session.uri.substringBefore('?')
        try {
            safeUri = URLDecoder.decode(safeUri, "UTF-8")
        } catch (_: Exception) {
        }

        if (safeUri == "/" || safeUri == "/player") {
            safeUri = "/player.html"
        }

        // Sécurité basique contre la traversée de répertoire
        val normalized = safeUri.removePrefix("/").replace("..", "")
        val ext = "." + normalized.substringAfterLast('.', "").lowercase()
        val mime = mimeTypes[ext] ?: "application/octet-stream"

        // 1. Chercher d'abord dans filesDir (fichiers synchronisés)
        val localFile = File(context.filesDir, normalized)
        if (localFile.exists() && localFile.isFile) {
            return serveFile(session, localFile, mime)
        }

        // 2. Sinon repli sur assets/ (player.html, img/splashscreen.png)
        return try {
            val assetBytes = context.assets.open(normalized).use { it.readBytes() }
            val resp = newFixedLengthResponse(
                Response.Status.OK,
                mime,
                ByteArrayInputStream(assetBytes),
                assetBytes.size.toLong()
            )
            addNoCacheHeaders(resp)
            resp
        } catch (e: Exception) {
            Log.w("LocalHttpServer", "404 Not Found: $normalized")
            newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Fichier non trouvé")
        }
    }

    private fun serveFile(session: IHTTPSession, file: File, mime: String): Response {
        val fileLen = file.length()
        val rangeHeader = session.headers["range"]

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val rangeValue = rangeHeader.substring("bytes=".length)
            val parts = rangeValue.split("-")
            val start = parts[0].toLongOrNull() ?: 0L
            val end = if (parts.size > 1 && parts[1].isNotEmpty()) {
                parts[1].toLongOrNull() ?: (fileLen - 1)
            } else {
                fileLen - 1
            }.coerceAtMost(fileLen - 1)

            if (start >= fileLen || start > end) {
                val resp = newFixedLengthResponse(
                    Response.Status.RANGE_NOT_SATISFIABLE,
                    MIME_PLAINTEXT,
                    ""
                )
                resp.addHeader("Content-Range", "bytes */$fileLen")
                return resp
            }

            val contentLength = end - start + 1
            val fis = FileInputStream(file)
            fis.skip(start)
            val resp = newFixedLengthResponse(
                Response.Status.PARTIAL_CONTENT,
                mime,
                BoundedInputStream(fis, contentLength),
                contentLength
            )
            resp.addHeader("Content-Range", "bytes $start-$end/$fileLen")
            resp.addHeader("Accept-Ranges", "bytes")
            return resp
        }

        val fis = FileInputStream(file)
        val resp = newFixedLengthResponse(Response.Status.OK, mime, fis, fileLen)
        resp.addHeader("Accept-Ranges", "bytes")
        addNoCacheHeaders(resp)
        return resp
    }

    private fun addNoCacheHeaders(resp: Response) {
        resp.addHeader("Cache-Control", "no-cache, no-store, must-revalidate")
        resp.addHeader("Pragma", "no-cache")
        resp.addHeader("Expires", "0")
    }

    private class BoundedInputStream(
        private val input: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = input.read()
            if (b != -1) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val count = input.read(b, off, toRead)
            if (count > 0) remaining -= count
            return count
        }

        override fun close() {
            input.close()
        }
    }
}
