package com.swonal.kiosk.server

import fi.iki.elonen.NanoHTTPD
import java.io.InputStream

/** Serves the packaged History dashboard independently of the optional Companion listener. */
internal class ReadinessAssetServer(private val openAsset: (String) -> InputStream?) :
    NanoHTTPD("127.0.0.1", 0) {

    override fun serve(session: IHTTPSession): Response {
        if (session.method != Method.GET && session.method != Method.HEAD) {
            return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "Read only")
        }
        val path = session.uri.removePrefix("/")
        if (path.contains("..") || path.contains('\\') || path.contains('\u0000') ||
            !(path == "readiness.html" || path == "readiness-fonts.css" ||
                path.startsWith("assets/") || path.startsWith("fonts/"))
        ) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Asset not found")
        }
        val asset = openAsset(path)
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Asset not found")
        return newChunkedResponse(Response.Status.OK, EmbeddedSwonalServer.guessMimeType(path), asset).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    companion object {
        private var shared: ReadinessAssetServer? = null

        /** Called on the IO dispatcher. The listener lives for the app process, like the renderer. */
        @Synchronized
        fun getOrStart(openAsset: (String) -> InputStream?): ReadinessAssetServer {
            shared?.takeIf { it.isAlive }?.let { return it }
            return ReadinessAssetServer(openAsset).also { server ->
                server.start(60_000, true)
                shared = server
            }
        }
    }
}
