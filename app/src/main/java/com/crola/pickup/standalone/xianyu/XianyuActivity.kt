package com.crola.pickup.standalone.xianyu

import android.os.Bundle
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.crola.pickup.service.AutoFetch
import com.crola.pickup.standalone.WebProfiles
import com.crola.pickup.ui.standalone.*
import com.crola.pickup.ui.theme.PickupTheme
import com.crola.pickup.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

class XianyuActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { PickupTheme { XianyuPage { finish() } } }
    }
}

@Composable
private fun XianyuPage(close: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val web = remember { WebView(context) }
    var available by remember { mutableStateOf(false) }
    var uid by remember { mutableStateOf("") }
    var signedIn by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("请在闲鱼官网登录，完成后自动同步「我买到的」中的物流。") }
    var cycle by remember { mutableIntStateOf(0) }
    val c = Tokens.colors

    DisposableEffect(web) {
        available = XianyuWeb.configure(web) { message = it }
        if (!available) message = "当前系统 WebView 不支持独立登录，请更新后重试。"
        onDispose {
            web.stopLoading()
            web.destroy()
        }
    }

    LaunchedEffect(available) {
        if (!available) return@LaunchedEffect
        val current = XianyuWeb.active(app)
        signedIn = current != null
        uid = current ?: "xy_" + UUID.randomUUID()
        if (signedIn) message = "正在同步我买到的包裹…"
        web.loadUrl(if (signedIn) XianyuOrders.BOUGHT else XianyuOrders.LOGIN)
    }

    LaunchedEffect(uid, cycle, clearing) {
        if (!available || uid.isEmpty() || clearing) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var last: String? = null
            var toOrders = !signedIn
            var loginTicks = 0
            var readyTicks = 0
            var synced = false
            while (isActive) {
                delay(if (synced) 2400L else 850L)
                val route = XianyuOrders.path(web.url)
                if (route == "/login") {
                    toOrders = true
                    synced = false
                    message = "请在闲鱼官网登录，完成后自动进入「我买到的」。"
                } else if (route == "/" && toOrders) {
                    toOrders = false
                    message = "正在打开我买到的订单…"
                    web.loadUrl(XianyuOrders.BOUGHT)
                    continue
                }
                val raw = XianyuWeb.read(web)
                val data = XianyuOrders.parse(web.url, raw, uid)
                if (route == "/login" || data?.loginRequired == true) {
                    readyTicks = 0
                    last = null
                    if (++loginTicks >= 3 && signedIn) {
                        XianyuWeb.forget(app, uid)
                        signedIn = false
                        uid = "xy_" + UUID.randomUUID()
                    }
                    message = "请在闲鱼网页完成登录，登录状态仅保留在本机。"
                    continue
                }
                loginTicks = 0
                if (data == null) {
                    readyTicks = 0
                    continue
                }
                // Wait for the list and any login overlay to settle before confirming an empty account.
                if (++readyTicks < 3 || raw == last) continue
                val saved = try {
                    XianyuWeb.store(app, uid, data, newLogin = !signedIn)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (!saved) {
                    message = "闲鱼登录状态有变化，请重新打开登录页。"
                    return@repeatOnLifecycle
                }
                WebProfiles.cookieManager(WebProfiles.XIANYU)?.flush()
                signedIn = true
                synced = true
                last = raw
                val count = data.parcels.size
                message = if (count == 0) "已登录。当前页暂无可同步的包裹，展开「查看物流」后会自动更新。"
                    else "已登录，已同步 ${count} 件闲鱼包裹。展开物流后会自动补充运单号。"
                if (data.parcels.any { it.trackingNo.isNotEmpty() }) AutoFetch.requestStationSync(app)
            }
        }
    }

    fun back() {
        if (web.canGoBack() && XianyuOrders.path(web.url) !in listOf("/bought", "/login", "/")) web.goBack()
        else close()
    }
    BackHandler { back() }
    StandaloneFrame("闲鱼登录", "官方 H5 · 我买到的", ::back, trailing = {
        if (available && uid.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                RowAction(if (signedIn) "刷新" else "我买到的", c.accent, {
                    message = "正在打开我买到的订单…"
                    web.loadUrl(XianyuOrders.BOUGHT)
                    cycle++
                }, enabled = !clearing)
                RowAction(if (signedIn) "退出登录" else "登录", c.inkSoft, {
                    if (signedIn) {
                        clearing = true
                        web.stopLoading()
                        scope.launch {
                            XianyuWeb.forget(app, uid)
                            WebProfiles.clearXianyu()
                            close()
                        }
                    } else {
                        web.loadUrl(XianyuOrders.LOGIN)
                        cycle++
                    }
                }, enabled = !clearing)
            }
        }
    }) {
        Notice(message, Tone.INFO, Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
        if (available) AndroidView(factory = { web }, modifier = Modifier.weight(1f).fillMaxWidth())
    }
}
