package com.opencall.relay.share

import android.graphics.Bitmap
import android.util.Log
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder

/**
 * Share OpenCall: the two QR codes — the standard Wi-Fi join payload and the
 * download URL — rendered with the same BarcodeEncoder the mesh QR screens use.
 */
object ShareQrBuilder {

    /** [security] is "WPA" or "SAE". Escapes the five characters the Wi-Fi QR format reserves. */
    fun wifiPayload(security: String, ssid: String, passphrase: String): String =
        "WIFI:T:$security;S:${escape(ssid)};P:${escape(passphrase)};;"

    fun urlPayload(url: String): String = url

    /** Backslash-escapes backslash, semicolon, comma, colon and double quote. */
    fun escape(value: String): String {
        val sb = StringBuilder(value.length + 8)
        for (ch in value) {
            if (ch == '\\' || ch == ';' || ch == ',' || ch == ':' || ch == '"') sb.append('\\')
            sb.append(ch)
        }
        return sb.toString()
    }

    /** Null if encoding fails (logged without the content, which includes the Wi-Fi password). */
    fun render(content: String, sizePx: Int): Bitmap? = try {
        BarcodeEncoder().encodeBitmap(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
    } catch (e: Exception) {
        Log.w("OFFTRACE", "SHARE: qr render failed ${e.javaClass.simpleName}")
        null
    }
}
