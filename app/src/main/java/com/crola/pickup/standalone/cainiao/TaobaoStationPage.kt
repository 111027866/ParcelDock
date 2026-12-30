package com.crola.pickup.standalone.cainiao

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.crola.pickup.model.CainiaoStationCode
import com.crola.pickup.standalone.WebProfiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URI
import kotlin.coroutines.resume

/** Use the identity page rendered by the existing Taobao browser profile. No header copying or form actions. */
internal object TaobaoStationPage {
    const val PAGE = "https://pages-fast.m.taobao.com/wow/z/uniapp/1011717/last-mile-fe/end-collect-platform/identity-code"
    private val page = URI(PAGE)
    internal fun allowed(s: String?): Boolean = runCatching {
        val uri = URI(s.orEmpty())
        uri.scheme == "https" && uri.host == page.host && uri.rawUserInfo == null &&
            uri.port in listOf(-1, 443) && uri.rawPath == page.rawPath
    }.getOrDefault(false)

    // Never return the body, phone number, QR image or other page content to native code.
    internal const val READ = """
        (() => {
          if (window !== top || location.origin + location.pathname !== '$PAGE') return {state:'redirect'};
          const body = (document.body?.innerText || '').replace(/[\u200B-\u200D\uFEFF]/g, '').slice(0,4096);
          if (/请登录|请先登录|重新登录|登录已失效/.test(body) ||
              [...document.querySelectorAll('iframe')].some(f => {
                try {return new URL(f.src).hostname === 'login.m.taobao.com' && f.offsetHeight > 100;}
                catch (_) {return false;}
              })) return {state:'login'};
          if (/请完成验证|验证身份|请先认证|请绑定手机号|请.*授权|同意并|去认证/.test(body)) return {state:'verify'};
          if (/身份码已失效|码已过期|刷新重试|加载失败/.test(body)) return {state:'unavailable'};
          const values = new Set();
          const collect = s => {
            const text = (s || '').replace(/[\u200B-\u200D\uFEFF]/g,'');
            for(const m of text.matchAll(/(?:^|[^A-Za-z0-9])(XNST(?:[ \t\u00a0]*\d){15,16}|CS80(?:[ \t\u00a0]*[A-Za-z0-9]){16})(?![a-zA-Z0-9])/g))
              values.add(m[1].replace(/\s/g,''));
          };
          collect(body);
          for (const e of document.querySelectorAll('span,p,div,img[alt],canvas[aria-label],svg text')) {
            if (e.childElementCount === 0 && e.getClientRects().length && getComputedStyle(e).visibility === 'visible')
              collect(e.getAttribute('aria-label') || e.getAttribute('alt') || e.innerText || e.textContent);
          }
          if (values.size !== 1) return {state:values.size ? 'ambiguous' : 'pending'};
          const code = [...values][0];
          const time = body.replace(code,' ').match(/(?:^|[^\d])(\d{1,4})\s*(分钟|秒)(?:内)?(?:后失效|有效)/);
          return {state:'ready',code,ttl:time?Number(time[1])*(time[2]==='分钟'?60:1):null};
        })()
    """

    internal class Reading(val state: String, val code: String = "", val seconds: Int = 0)
    internal fun parse(data: String?): Reading {
        val obj = runCatching { JSONObject(data.orEmpty()) }.getOrNull() ?: return Reading("pending")
        val state = obj.optString("state")
        if (state in setOf("login", "verify", "ambiguous", "unavailable", "redirect")) return Reading(state)
        if (state != "ready") return Reading("pending")
        val code = obj.optString("code")
        if (!CainiaoStationCode.isPreferred(code)) return Reading("unsupported")
        val ttl = if (obj.isNull("ttl")) 0 else obj.optInt("ttl", -1).takeIf { it > 0 }
            ?: return Reading("unavailable")
        return Reading(state, code, ttl.coerceAtMost(1800))
    }

    private suspend fun read(web: WebView): Reading = suspendCancellableCoroutine { continuation ->
        web.evaluateJavascript(READ) { raw ->
            if (continuation.isActive) continuation.resume(parse(raw))
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetch(ctx: Context, uid: String): Reading = withContext(Dispatchers.Main.immediate) {
        val web = WebView(ctx)
        try {
            val cm = if (WebProfiles.supported()) WebProfiles.bind(web, WebProfiles.CAINIAO)
                ?: return@withContext Reading("profile") else CookieManager.getInstance()
            fun owner(): Boolean {
                val auth = TaobaoAuth.from(CainiaoCookies.collect(cm))
                return uid.isNotBlank() && auth.hasLogin && auth.uid == uid
            }
            if (!owner()) return@withContext Reading("account")
            cm.setAcceptThirdPartyCookies(web, true)
            web.settings.apply {
                loadWithOverviewMode = true
                useWideViewPort = true
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            var blocked = false
            web.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                    if (!req.isForMainFrame) return false
                    blocked = !allowed(req.url.toString())
                    return blocked
                }
                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    if (!allowed(url)) {
                        blocked = true
                        view.stopLoading()
                    }
                }
            }
            val host = (ctx as? android.app.Activity)?.findViewById<android.view.ViewGroup>(android.R.id.content)
            if (host != null) {
                web.importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                web.isFocusable = false
                web.alpha = 0f
                web.isEnabled = false
                host.addView(web, 0, android.view.ViewGroup.LayoutParams(-1, -1))
            } else {
                val metrics = ctx.resources.displayMetrics
                web.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
            }
            web.loadUrl(PAGE)
            var last = Reading("loading")
            withTimeoutOrNull(6_500L) {
                repeat(16) {
                    delay(400)
                    if (blocked) return@withTimeoutOrNull Reading("redirect")
                    if (!allowed(web.url)) return@repeat
                    last = read(web)
                    if (last.state != "pending") {
                        return@withTimeoutOrNull if (allowed(web.url) && owner()) last else Reading("account")
                    }
                }
                last
            } ?: last
        } finally {
            (web.parent as? android.view.ViewGroup)?.removeView(web)
            web.stopLoading()
            web.destroy()
        }
    }
}
