package com.crola.pickup.standalone.pdd

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.crola.pickup.standalone.WebProfiles
import com.crola.pickup.store.CredentialRow
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.components.ActionButton
import com.crola.pickup.ui.components.CircleIconButton
import com.crola.pickup.ui.standalone.RowAction
import com.crola.pickup.ui.theme.PickupIcons
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun PddWebLogin(
    profile: String,
    qr: Boolean,
    onDismiss: () -> Unit,
    onConnected: (PddStandalone.AccountFetch) -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val web = remember(profile) { WebView(context) }
    val cookies = remember(web) {
        if (profile == PddWebSync.SHARED) PddWebSync.manager(profile) else WebProfiles.bind(web, profile)
    }
    var message by remember { mutableStateOf(if (qr) "请用已登录的拼多多扫码，并在拼多多内确认。" else "请在拼多多网页完成登录与验证。") }
    var busy by remember { mutableStateOf(false) }
    var savingImage by remember { mutableStateOf(false) }
    var temporary by remember { mutableStateOf<Uri?>(null) }
    var loginPage by remember { mutableStateOf(false) }
    var connected by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(0) }
    var popupRequested by remember { mutableStateOf(false) }
    var qrReady by remember { mutableStateOf(false) }
    val resumed = { lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }

    fun discardImage() {
        temporary?.let { PddQr.cleanup(app, it) }
        temporary = null
    }

    DisposableEffect(web) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && temporary != null) discardImage()
        }
        lifecycle.addObserver(observer)
        if (cookies == null) {
            message = "无法隔离账号，请更新系统 WebView 后重试。"
        } else {
            web.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                setSupportMultipleWindows(false)
            }
            web.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val block = !PddWebSync.allowed(request.url.toString())
                    if (block && request.isForMainFrame && request.url.scheme == "https")
                        message = "已停止站外跳转，请在当前官方页面完成验证。"
                    return block && request.isForMainFrame
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    loginPage = false
                    qrReady = false
                    if (!PddWebSync.allowed(url)) view.stopLoading()
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    loginPage = PddWebSync.allowed(url, loginOnly = true)
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) message = "网页加载失败，请检查网络后刷新。"
                }
            }
            web.loadUrl(PddWebSync.LOGIN)
        }
        onDispose {
            lifecycle.removeObserver(observer)
            discardImage()
            web.stopLoading()
            web.destroy()
            if (!connected && (context as? ComponentActivity)?.isChangingConfigurations != true && cookies != null)
                PddWebSync.clear(profile)
        }
    }

    // Opening the popup does not authorize the account. Never reopen the scanner on resume.
    LaunchedEffect(loginPage, retry) {
        if (!qr || !loginPage || popupRequested) return@LaunchedEffect
        repeat(15) { attempt ->
            if (qrReady || busy) return@LaunchedEffect
            if (resumed() && PddWebSync.allowed(web.url, loginOnly = true)) {
                if (!popupRequested && attempt < 6) {
                    web.evaluateJavascript(PddQr.OPEN) { if (it == "true") popupRequested = true }
                }
                web.evaluateJavascript(PddQr.READY) {
                    if (it == "true" && !busy && loginPage) {
                        qrReady = true
                        message = "二维码已就绪，请用拼多多扫一扫，确认后返回助手。"
                    }
                }
            }
            delay(650)
        }
        if (!qrReady && !busy) message = "尚未检测到二维码，请在网页选择扫码登录，或返回改用悬浮识码。"
    }

    // Verification redirects and SPA logins do not always fire onPageFinished. Verify a signed-in
    // account against the pickup service before replacing a working profile or reporting success.
    LaunchedEffect(web, retry) {
        if (cookies == null) return@LaunchedEffect
        repeat(240) {
            delay(1_000)
            if (!resumed() || !PddWebSync.allowed(web.url)) return@repeat
            val uid = PddWebSync.owner(cookies.getCookie(PddWebSync.ORIGIN).orEmpty()) ?: return@repeat
            busy = true
            message = "正在核对账号并同步取件码…"
            val row = CredentialRow("pdd", uid, "", "pdd_web", System.currentTimeMillis(), "", profile)
            val snapshot = withContext(Dispatchers.IO) { runCatching { PddWebSync.read(app, row) }.getOrNull() }
            if (snapshot == null || !snapshot.verified ||
                PddWebSync.owner(cookies.getCookie(PddWebSync.ORIGIN).orEmpty()) != uid) {
                busy = false
                message = snapshot?.summary?.error?.ifBlank { null } ?: "未能核对登录，请完成网页验证后点「重试」。"
                return@LaunchedEffect
            }
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    cookies.flush()
                    val db = PickupDb.get(app)
                    val prior = db.savePddWebLogin(uid, profile, row.updatedAt) {
                        PddWebSync.store(db, row, snapshot)
                    }
                    runCatching { IngestHandler.notifyDataChanged(app) }
                    prior
                }
            }
            busy = false
            if (saved.isFailure) {
                message = "保存账号失败，请重试。"
                return@LaunchedEffect
            }
            connected = true
            saved.getOrNull()?.let { PddWebSync.clear(it, uid) }
            onConnected(snapshot.summary)
            return@LaunchedEffect
        }
        message = "本次检测已超时，请刷新二维码后重试。"
    }

    fun handOff() {
        if (Build.VERSION.SDK_INT < 29 || !PddWebSync.allowed(web.url, loginOnly = true)) return
        savingImage = true
        web.evaluateJavascript(PddQr.IMAGE) { raw ->
            val png = raw?.removeSurrounding("\"").orEmpty()
            if (png.length !in 32..350_000 || !resumed() || !PddWebSync.allowed(web.url, loginOnly = true)) {
                savingImage = false
                message = "请等二维码显示后再试，已过期请在网页刷新。"
                return@evaluateJavascript
            }
            scope.launch {
                discardImage()
                val uri = withContext(Dispatchers.IO) { runCatching { PddQr.save(app, png) }.getOrNull() }
                savingImage = false
                if (uri == null) {
                    message = "无法保存二维码，可用另一台设备直接扫码。"
                } else if (resumed() && loginPage && !busy) {
                    temporary = uri
                    message = "在扫一扫中选「相册」，确认登录后返回这里。"
                    if (!PddQr.launch(context, scanner = true)) discardImage()
                } else PddQr.cleanup(app, uri)
            }
        }
    }

    val c = Tokens.colors
    Dialog(onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().fillMaxHeight(0.93f)
            .padding(12.dp).background(c.surface, RoundedCornerShape(Radius.sheet)).padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (qr) "拼多多扫码" else "拼多多登录", Modifier.weight(1f), style = Type.title, color = c.ink)
                RowAction("刷新", c.inkSoft, enabled = !busy && cookies != null, onClick = {
                    discardImage()
                    popupRequested = false
                    loginPage = false
                    retry++
                    web.loadUrl(PddWebSync.LOGIN)
                })
                RowAction("重试", c.accent, enabled = !busy && cookies != null, onClick = { retry++ })
                CircleIconButton(PickupIcons.Close, "关闭", onClick = onDismiss, enabled = !busy)
            }
            Text(message, style = Type.meta, color = c.inkSoft)
            Spacer(Modifier.height(8.dp))
            AndroidView(factory = { web }, modifier = Modifier.fillMaxWidth().weight(1f))
            if (qr && loginPage && Build.VERSION.SDK_INT >= 29) {
                Text("登录码仅限本人使用。临时图片会在返回或 2 分钟后清理，请勿转发。",
                    style = Type.caption, color = c.inkSoft, modifier = Modifier.padding(vertical = 8.dp))
                ActionButton("临时保存并打开扫一扫", onClick = { handOff() },
                    enabled = !busy && !savingImage, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}
