package com.crola.pickup.standalone.xianyu

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.crola.pickup.model.Apps
import com.crola.pickup.standalone.WebProfiles
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.PickupDb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

internal object XianyuWeb {
    @SuppressLint("SetJavaScriptEnabled")
    fun configure(web: WebView, problem: (String) -> Unit): Boolean {
        val profile = WebProfiles.bind(web, WebProfiles.XIANYU) ?: return false
        profile.setAcceptThirdPartyCookies(web, true)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                val block = !XianyuImport.allowed(request.url.toString(), navigation = true)
                if (block) problem("请在闲鱼网页内完成登录")
                return block
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                if (!XianyuImport.allowed(url, navigation = true)) {
                    view.stopLoading()
                    problem("跳转已中止，请重新打开闲鱼登录")
                }
            }

            override fun onReceivedError(view: WebView, req: WebResourceRequest, error: android.webkit.WebResourceError) {
                if (req.isForMainFrame) problem("网页加载失败，请检查网络后重试")
            }
        }
        return true
    }

    suspend fun read(web: WebView): String? {
        val url = web.url
        if (XianyuOrders.path(url) != "/bought") return null
        return suspendCancellableCoroutine { continuation ->
            web.evaluateJavascript(XianyuOrders.READ) { raw ->
                if (continuation.isActive) continuation.resume(raw.takeIf { web.url == url })
            }
        }
    }

    suspend fun active(ctx: Context) = withContext(Dispatchers.IO) {
        PickupDb.get(ctx).credentials(Apps.XIANYU).singleOrNull { it.kind == XianyuOrders.KIND }?.uid
    }

    suspend fun store(ctx: Context, uid: String, data: XianyuOrders.Snapshot, newLogin: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            if (data.loginRequired) return@withContext false
            val saved = PickupDb.get(ctx).saveXianyuWeb(uid, data.parcels, newLogin)
            if (saved) IngestHandler.notifyDataChanged(ctx)
            saved
        }

    suspend fun forget(ctx: Context, uid: String) = withContext(Dispatchers.IO) {
        PickupDb.get(ctx).deleteCredential(Apps.XIANYU, uid)
        IngestHandler.notifyDataChanged(ctx)
    }

    /** Explicit home pull-to-refresh only. Never start a login prompt or edit a form. */
    suspend fun refresh(ctx: Context): String? = withContext(Dispatchers.Main.immediate) {
        val uid = active(ctx) ?: return@withContext null
        val web = WebView(ctx)
        try {
            var issue: String? = null
            if (!configure(web) { issue = it }) return@withContext "请更新系统 WebView 后再同步闲鱼"
            val metrics = ctx.resources.displayMetrics
            web.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
            web.loadUrl(XianyuOrders.BOUGHT)
            val snapshot = withTimeoutOrNull(10_000L) {
                var ready: XianyuOrders.Snapshot? = null
                var consecutive = 0
                repeat(18) {
                    delay(500L)
                    if (issue != null) return@withTimeoutOrNull null
                    val path = XianyuOrders.path(web.url)
                    val result = if (path == "/login") XianyuOrders.Snapshot(true, emptyList()) else {
                        val raw = read(web)
                        XianyuOrders.parse(web.url, raw, uid)
                    }
                    if (result == null || result.loginRequired != ready?.loginRequired) consecutive = 0
                    ready = result
                    if (result != null && (++consecutive >= 5 || result.parcels.isNotEmpty())) return@withTimeoutOrNull result
                }
                ready
            } ?: return@withContext issue ?: "闲鱼暂未加载完成，请在「我的」检查闲鱼登录"
            if (snapshot.loginRequired) {
                forget(ctx, uid)
                return@withContext "闲鱼登录已过期，请在「我的」重新登录"
            }
            if (snapshot.parcels.isNotEmpty()) store(ctx, uid, snapshot, newLogin = false)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            "闲鱼同步失败，请稍后再试"
        } finally {
            web.stopLoading()
            web.destroy()
        }
    }
}
