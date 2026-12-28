package com.crola.pickup.standalone.pdd

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import android.widget.Toast
import androidx.annotation.RequiresApi
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** User-initiated handoff of the visible, official login QR. No QR payloads in intents or logs. */
internal object PddQr {
    private const val SCAN = "pinduoduo://com.xunmeng.pinduoduo/qr_scan.html?show_album_button=true"
    private const val GUARD = """if (self !== top || location.origin !== 'https://m.pinduoduo.net'
        || location.pathname !== '/login.html') return null;"""

    // Only request the site's own popup. Do not modify page configuration, synthesize login
    // responses or submit verification forms. The page handles challenge expiry and polling.
    const val OPEN = """(function(){
        $GUARD
        if (document.querySelector('.qr-code-login-container')) return true;
        const button = document.querySelector('#login .qrcode-login');
        if (button && !button.disabled && button.getClientRects().length) {
            button.click();
            return true;
        }
        const box = document.querySelector('#login .login-box');
        if (!box) return false;
        const key = Object.keys(box).find(k => /^__react(Fiber|InternalInstance)/.test(k));
        let node = box[key];
        for (let n=0; node && n<32; n++, node=node.return) {
            const actions = node.memoizedProps && node.memoizedProps.store;
            if (actions && typeof actions.showQRCodeLoginPopup === 'function') {
                actions.showQRCodeLoginPopup();
                return true;
            }
        }
        return false;
    })()"""

    const val READY = """(function(){
        $GUARD
        const wrap = document.querySelector('.qr-code-login-container .qr-code-wrapper');
        if (!wrap || !wrap.getClientRects().length) return false;
        const code = wrap.querySelector('canvas, img');
        const mask = document.querySelector('.qr-code-login-container .qr-code-mask');
        return !!code && !!code.getClientRects().length && (code.naturalWidth || code.width) >= 64
            && !(mask && mask.getClientRects().length);
    })()"""

    const val IMAGE = """(function(){
        $GUARD
        const popup = document.querySelector('.qr-code-login-container');
        if (!popup || !popup.getClientRects().length) return null;
        const mask = popup.querySelector('.qr-code-mask');
        if (mask && mask.getClientRects().length) return null;
        const el = popup.querySelector('.qr-code-wrapper canvas, .qr-code-wrapper img');
        if (!el || !el.getClientRects().length) return null;
        const data = el.tagName === 'CANVAS' ? el.toDataURL('image/png') : el.src;
        return data && data.startsWith('data:image/png;base64,') && data.length <= 350000
            ? data.substring(22) : null;
    })()"""

    fun scanIntent() = Intent(Intent.ACTION_VIEW, Uri.parse(SCAN)).apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
        setPackage(PddStandalone.PKG)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun launch(context: Context, scanner: Boolean = false): Boolean {
        if (scanner && runCatching { context.startActivity(scanIntent()) }.isSuccess) return true
        val opened = runCatching {
            val intent = context.packageManager.getLaunchIntentForPackage(PddStandalone.PKG) ?: return@runCatching false
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
        if (!opened || scanner) Toast.makeText(context, when {
            opened -> "请打开拼多多的扫一扫，从相册选择刚保存的二维码"
            else -> "无法打开拼多多，请检查安装和应用权限，或用另一台设备扫码"
        }, Toast.LENGTH_LONG).show()
        return opened
    }

    private val cleaner = Executors.newSingleThreadScheduledExecutor()
    private val images get() = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("temporary_pdd_qr", Context.MODE_PRIVATE)

    /** Also collect orphaned images on the next process start if Android killed us during scanning. */
    fun cleanup(ctx: Context, uri: Uri? = null) {
        cleaner.execute {
            val journal = prefs(ctx)
            val pending = uri?.let { listOf(it.toString()) } ?: journal.all.keys
            for (key in pending) {
                if (!key.startsWith("$images/") || key.substringAfterLast('/').toLongOrNull() == null) continue
                if (runCatching { ctx.contentResolver.delete(Uri.parse(key), null, null) }.isSuccess)
                    journal.edit().remove(key).apply()
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun save(ctx: Context, encoded: String): Uri {
        require(encoded.length in 32..350_000)
        val bytes = Base64.decode(encoded, Base64.DEFAULT)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outMimeType == "image/png" && bounds.outWidth in 64..1536 && bounds.outWidth == bounds.outHeight)
        val src = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        val margin = src.width / 8
        val size = src.width + 2 * margin
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            drawBitmap(src, margin.toFloat(), margin.toFloat(), null)
        }
        src.recycle()
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "ParcelDock-${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ParcelDock")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = requireNotNull(resolver.insert(images, values))
        try {
            check(prefs(ctx).edit().putBoolean(uri.toString(), true).commit())
            requireNotNull(resolver.openOutputStream(uri)).use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1)
            cleaner.schedule({ cleanup(ctx, uri) }, 120, TimeUnit.SECONDS)
            return uri
        } catch (e: Exception) {
            cleanup(ctx, uri)
            throw e
        } finally {
            bitmap.recycle()
        }
    }
}
