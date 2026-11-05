package com.harvey.pcruntimeparaandroid.data.net

/**
 * User-Agent común para las descargas. Algunos CDN (MediaFire) responden 400 a
 * clientes desconocidos, así que se presenta un UA de navegador con el nombre
 * de la app al final para poder identificarla en los logs del servidor.
 */
const val DOWNLOAD_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "PCRuntimeParaAndroid/0.3.1 Chrome/124.0.0.0 Mobile Safari/537.36"
