package com.harvey.pcruntimeparaandroid.data.net

import java.net.HttpURLConnection
import java.net.URL

/**
 * MediaFire no ofrece descarga directa sin cuenta: sus enlaces "normales"
 * (`mediafire.com/file/<key>/<nombre>/file`) son páginas HTML que contienen un
 * enlace `download####.mediafire.com/...` con caducidad.
 *
 * Este resolvedor obtiene ese enlace **en el momento de descargar**, de modo
 * que se puede usar MediaFire como espejo de último recurso sin que caduque.
 * Si algo falla devuelve la URL original (la descarga fallará con su error).
 */
object MediaFireResolver {

    /** Enlace directo embebido en la página. */
    private val DIRECT = Regex("""https://download\d*\.mediafire\.com/[^"'<>\s\\]+""")

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    /** ¿Es una página de archivo de MediaFire (no ya un enlace directo)? */
    fun isFilePage(url: String): Boolean =
        url.contains("mediafire.com/file/") && !url.contains("download")

    /** Devuelve el enlace directo, o [url] si no se pudo resolver. */
    fun resolve(url: String): String {
        if (!isFilePage(url)) return url
        return runCatching {
            val html = fetchPage(url, maxRedirects = 5, maxBytes = 2 * 1024 * 1024)
                ?: return url
            // La página puede traer el enlace con entidades HTML o barras escapadas.
            val clean = html.replace("&amp;", "&").replace("\\/", "/")
            DIRECT.find(clean)?.value ?: url
        }.getOrDefault(url)
    }

    private fun fetchPage(url: String, maxRedirects: Int, maxBytes: Int): String? {
        var current = URL(url)
        var redirects = 0
        while (redirects <= maxRedirects) {
            val connection = (current.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "text/html,application/xhtml+xml")
                setRequestProperty("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
            }
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location") ?: return null
                    current = URL(current, location)
                    redirects++
                    continue
                }
                if (code !in 200..299) return null
                connection.inputStream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    val out = StringBuilder()
                    var total = 0
                    // Se lee la página completa (hasta 2 MB): el enlace directo
                    // puede estar muy abajo (en la página real aparece sobre el
                    // byte 136.000), así que no se puede cortar por la primera
                    // aparición de "download".
                    while (total < maxBytes) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.append(String(buffer, 0, read, Charsets.UTF_8))
                        total += read
                    }
                    return out.toString()
                }
            } finally {
                runCatching { connection.disconnect() }
            }
        }
        return null
    }
}
