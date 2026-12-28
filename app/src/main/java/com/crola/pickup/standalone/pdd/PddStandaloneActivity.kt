package com.crola.pickup.standalone.pdd

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.crola.pickup.store.CredentialRow
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.components.ActionButton
import com.crola.pickup.ui.components.ConfirmDialog
import com.crola.pickup.ui.components.Hairline
import com.crola.pickup.ui.standalone.MetaChip
import com.crola.pickup.ui.standalone.Notice
import com.crola.pickup.ui.standalone.RowAction
import com.crola.pickup.ui.standalone.SectionLabel
import com.crola.pickup.ui.standalone.StandaloneCard
import com.crola.pickup.ui.standalone.StandaloneField
import com.crola.pickup.ui.standalone.StandalonePage
import com.crola.pickup.ui.standalone.Tone
import com.crola.pickup.ui.theme.PickupIcons
import com.crola.pickup.ui.theme.PickupTheme
import com.crola.pickup.ui.theme.Space
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Official web sign-in first. Existing App synchronization remains optional. */
class PddStandaloneActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = applicationContext
        val extras = PddExtras(
            importJson = intent?.getStringExtra("import_json"),
            accessToken = intent?.getStringExtra("access_token"),
            uid = intent?.getStringExtra("uid"),
            label = intent?.getStringExtra("label") ?: "",
            deleteUid = intent?.getStringExtra("delete_uid"),
            auto = intent?.getBooleanExtra("auto", false) == true,
        )
        setContent {
            PickupTheme {
                PddStandaloneScreen(
                    app = app,
                    extras = extras,
                    onBack = { finish() },
                )
            }
        }
    }
}

private data class PddExtras(
    val importJson: String?,
    val accessToken: String?,
    val uid: String?,
    val label: String,
    val deleteUid: String?,
    val auto: Boolean,
)

private const val LOG_TAG = "PddStandalone"

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun PddStandaloneScreen(app: Context, extras: PddExtras, onBack: () -> Unit) {
    val c = Tokens.colors
    val context = LocalContext.current
    val isTablet = LocalConfiguration.current.smallestScreenWidthDp >= 600
    // With the keyboard open, Back should dismiss the IME, not finish the page.
    val imeVisible = WindowInsets.isImeVisible
    val keyboard = LocalSoftwareKeyboardController.current
    BackHandler(enabled = true) {
        if (imeVisible) {
            keyboard?.hide()
        } else {
            onBack()
        }
    }
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var creds by remember { mutableStateOf<List<CredentialRow>>(emptyList()) }
    var hookEnv by remember { mutableStateOf(PddStandalone.HookEnvStatus(false, false, false, false, 0)) }
    var statusLine by remember { mutableStateOf("正在读取拼多多账号…") }
    var refreshBusy by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<PddStandalone.AccountFetch>>(emptyList()) }
    var resultsNote by remember { mutableStateOf("") }

    var importText by remember { mutableStateOf("") }
    var uidText by remember { mutableStateOf("") }
    var importMsg by remember { mutableStateOf("") }
    var importTone by remember { mutableStateOf(Tone.NEUTRAL) }

    var pendingDelete by remember { mutableStateOf<CredentialRow?>(null) }
    var profile by rememberSaveable { mutableStateOf<String?>(null) }
    var qr by rememberSaveable { mutableStateOf(true) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }

    fun startLogin(scan: Boolean) {
        val next = PddWebSync.newProfile()
        if (next == PddWebSync.SHARED && creds.any { it.webProfile == next }) {
            statusLine = "当前系统 WebView 只支持一个拼多多网页账号。请先移除旧网页登录，或更新系统 WebView 后再添加。"
            return
        }
        qr = scan
        profile = next
    }

    suspend fun reloadCreds() {
        val (rows, env) = withContext(Dispatchers.IO) {
            val r = runCatching {
                val db = PickupDb.get(app)
                db.pddWebLogins() + db.credentials("pdd")
            }.getOrDefault(emptyList())
                .sortedBy { PddStandalone.kindPriority(it.kind) }
            val e = runCatching { PddStandalone.hookEnvStatus(app) }
                .getOrDefault(PddStandalone.HookEnvStatus(false, false, false, false, 0))
            r to e
        }
        creds = rows
        hookEnv = env
        ready = true
        statusLine = when {
            rows.isEmpty() -> "先登录一个拼多多账号，助手会自动同步驿站包裹和取件码。"
            else -> "已连接 ${rows.distinctBy { it.uid }.size} 个拼多多账号，可继续添加其他账号。"
        }
        Log.i(LOG_TAG, "credentials=${rows.size} hookToken=${env.hasHookToken}")
    }

    fun startRefreshAll(onlyUid: String? = null) {
        if (refreshBusy) return
        refreshBusy = true
        results = emptyList()
        resultsNote = if (onlyUid != null) "正在同步刚登录的账号…" else "正在同步已保存账号的包裹…"
        scope.launch {
            try {
                val attempt = withContext(Dispatchers.IO) {
                    runCatching { PddStandalone.fetchAndStoreAll(app, onlyUid) }
                }
                val list = attempt.getOrDefault(emptyList())
                results = list
                reloadCreds()
                resultsNote = when {
                    attempt.isFailure -> "同步失败，请稍后重试"
                    list.isEmpty() -> "未找到可同步的账号"
                    list.all { it.error.isNotEmpty() && it.parcels == 0 } -> "同步未完成，请检查登录状态"
                    list.any { it.error.isNotEmpty() } -> "部分同步成功，共 ${list.sumOf { it.parcels }} 个包裹"
                    else -> "同步完成，共 ${list.sumOf { it.parcels }} 个包裹，${list.sumOf { it.withCode }} 个取件码"
                }
                statusLine = resultsNote
            } finally {
                refreshBusy = false
            }
        }
    }

    fun doImport() {
        val input = importText.trim()
        if (input.isEmpty()) {
            importMsg = "请输入 pinUserFile JSON 或 access_token"
            importTone = Tone.DANGER
            return
        }
        val uid = uidText.trim()
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    if (input.startsWith("{")) {
                        PddStandalone.importPinUserJson(app, input)
                    } else {
                        PddStandalone.importToken(app, input, uid)
                    }
                }.getOrDefault(false)
            }
            importMsg = if (ok) "凭证已导入" else "导入失败：需要 access_token + uid"
            importTone = if (ok) Tone.SUCCESS else Tone.DANGER
            Log.i(LOG_TAG, "manual import ok=$ok")
            if (ok) {
                importText = ""
                uidText = ""
                reloadCreds()
            }
        }
    }

    LaunchedEffect(Unit) {
        // 自动化/调试入口：--es import_json '{"access_token":"...","uid":"..."}' 等
        extras.importJson?.takeIf { it.isNotBlank() }?.let { json ->
            val ok = withContext(Dispatchers.IO) {
                runCatching { PddStandalone.importPinUserJson(app, json) }.getOrDefault(false)
            }
            Log.i(LOG_TAG, "auto import json ok=$ok")
        }
        val tokenExtra = extras.accessToken
        val uidExtra = extras.uid
        if (!tokenExtra.isNullOrBlank() && !uidExtra.isNullOrBlank()) {
            val label = extras.label
            val ok = withContext(Dispatchers.IO) {
                runCatching { PddStandalone.importToken(app, tokenExtra, uidExtra, label) }.getOrDefault(false)
            }
            Log.i(LOG_TAG, "auto import token ok=$ok")
        }
        extras.deleteUid?.takeIf { it.isNotBlank() }?.let { uid ->
            withContext(Dispatchers.IO) {
                runCatching { PickupDb.get(app).deleteCredential("pdd", uid) }
                // Internal automation only removes the legacy App credential.
            }
            Log.i(LOG_TAG, "removed legacy credential")
        }
        reloadCreds()
        if (extras.auto) startRefreshAll()
    }

    // Reload hook status & auto-sync whenever the user returns from PDD App.
    DisposableEffect(lifecycleOwner) {
        var skippedInitialResume = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (!skippedInitialResume) {
                    skippedInitialResume = true
                } else {
                    scope.launch {
                        val hadToken = hookEnv.hasHookToken
                        reloadCreds()
                        if (profile == null && !hadToken && hookEnv.hasHookToken && !refreshBusy) {
                            startRefreshAll()
                        }
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    StandalonePage(
        title = "拼多多",
        subtitle = "免 Root 登录 · 数据仅存本机",
        onBack = onBack,
    ) {
        item(key = "status") {
            Notice(
                text = statusLine,
                tone = if (hookEnv.hasHookToken) Tone.SUCCESS else Tone.NEUTRAL,
                modifier = Modifier.padding(horizontal = Space.xl).padding(top = Space.xs),
            )
        }

        item(key = "quick-head") { SectionLabel("扫码授权 · 免 Root") }
        item(key = "quick-card") {
            StandaloneCard {
                Text("用已登录拼多多的手机扫码确认。可用另一台设备扫码，同机可从相册识别。能否保持双端在线由拼多多决定。",
                    style = Type.meta, color = c.inkSoft)
                Spacer(Modifier.height(12.dp))
                ActionButton(
                    label = "拼多多扫码登录", enabled = ready && !refreshBusy,
                    onClick = { startLogin(true) }, modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                Text("没有扫码入口时可用普通网页登录，短信登录可能使官方 App 下线。也可返回首页使用悬浮识码。",
                    style = Type.caption, color = c.inkSoft)
                Spacer(Modifier.height(8.dp))
                ActionButton(
                    label = if (isTablet) "平板网页登录" else "网页登录",
                    primary = false, enabled = ready && !refreshBusy,
                    onClick = { startLogin(false) }, modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        item(key = "accounts-head") {
            SectionLabel("已保存的拼多多账号", trailing = "${creds.distinctBy { it.uid }.size} 个")
        }
        item(key = "accounts-card") {
            StandaloneCard {
                if (creds.isEmpty()) {
                    Text(
                        text = "暂无账号，扫码授权后会在这里显示。",
                        style = Type.meta,
                        color = c.inkFaint,
                    )
                } else {
                    creds.forEachIndexed { index, row ->
                        if (index > 0) {
                            Spacer(Modifier.height(10.dp))
                            Hairline()
                            Spacer(Modifier.height(10.dp))
                        }
                        PddCredentialRow(row = row, onDelete = { pendingDelete = row })
                    }
                }
            }
        }
        item(key = "refresh") {
            ActionButton(
                label = if (refreshBusy) "正在同步全部账号…" else "立即同步包裹与取件码",
                onClick = { startRefreshAll() },
                enabled = !refreshBusy && creds.isNotEmpty(),
                icon = Icons.Filled.Refresh,
                modifier = Modifier
                    .padding(horizontal = Space.xl)
                    .padding(top = 12.dp)
                    .fillMaxWidth(),
            )
        }
        if (results.isNotEmpty() || resultsNote.isNotEmpty()) {
            item(key = "results") {
                StandaloneCard(modifier = Modifier.padding(top = 12.dp), title = "同步结果") {
                    if (resultsNote.isNotEmpty()) {
                        Text(
                            text = resultsNote,
                            style = Type.meta,
                            color = if (results.isEmpty() && !refreshBusy) c.danger else c.inkSoft,
                        )
                    }
                    results.forEachIndexed { index, r ->
                        if (index > 0 || resultsNote.isNotEmpty()) Spacer(Modifier.height(8.dp))
                        val label = r.label.ifEmpty { r.uid.take(8) }
                        Text(
                            text = "$label（${r.uid.takeLast(4)}）",
                            style = Type.bodyStrong,
                            color = c.ink,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "订单 ${r.orders} · 已发货 ${r.shipped} · 物流 ${r.parcels} · 取件码 ${r.withCode}",
                            style = Type.meta,
                            color = c.inkSoft,
                        )
                        if (r.error.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Notice(text = r.error, tone = Tone.DANGER)
                        }
                    }
                }
            }
        }

        item(key = "advanced") {
            ActionButton(
                label = if (advanced) "收起进阶设置" else "进阶设置",
                primary = false, onClick = { advanced = !advanced },
                modifier = Modifier.padding(horizontal = Space.xl, vertical = 16.dp).fillMaxWidth(),
            )
        }
        if (advanced) {
            item(key = "hook-card") {
                StandaloneCard(title = "同步本机拼多多 App") {
                    Text("需要手机已 Root。在 LSPosed 中启用取件码助手并勾选拼多多。普通用户可以跳过，不影响扫码和网页登录。",
                        style = Type.meta, color = c.inkSoft)
                    Spacer(Modifier.height(10.dp))
                    MetaChip(
                        text = if (hookEnv.hasHookToken) "已连接" else "尚未连接",
                        color = if (hookEnv.hasHookToken) c.success else c.inkSoft,
                        container = if (hookEnv.hasHookToken) c.successSoft else c.surfaceAlt,
                    )
                    Spacer(Modifier.height(10.dp))
                    ActionButton("打开拼多多 App", primary = false, icon = PickupIcons.OpenExternal,
                        onClick = { PddQr.launch(context) }, modifier = Modifier.fillMaxWidth())
                }
            }
            item(key = "import-head") { SectionLabel("手动导入（无 PDD App 时兜底）") }
            item(key = "import-card") {
                StandaloneCard {
                    StandaloneField(
                        value = importText,
                        onValueChange = { importText = it },
                        placeholder = "粘贴 pinUserFile JSON（含 access_token/uid），或只粘贴 access_token",
                        singleLine = false,
                        maxLines = 5,
                    )
                    Spacer(Modifier.height(10.dp))
                    StandaloneField(
                        value = uidText,
                        onValueChange = { uidText = it },
                        placeholder = "只粘贴 token 时填 uid（JSON 导入可留空）",
                    )
                    Spacer(Modifier.height(10.dp))
                    ActionButton(
                        label = "导入凭证",
                        onClick = { doImport() },
                        primary = false,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (importMsg.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Notice(text = importMsg, tone = importTone)
                    }
                }
            }
        }
    }

    pendingDelete?.let { row ->
        val label = row.label.ifEmpty { "未命名" }
        ConfirmDialog(
            title = "删除凭证",
            message = "删除「$label」（uid 尾号 ${row.uid.takeLast(4)}）的拼多多凭证？账号与包裹数据保留。",
            confirmLabel = "删除",
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                scope.launch {
                    val removed = withContext(Dispatchers.IO) {
                        val db = PickupDb.get(app)
                        if (row.webProfile.isNotEmpty()) db.deletePddWebLogin(row) else {
                            db.deleteCredential("pdd", row.uid)
                            if (row.token.isNotEmpty() && db.getConfig("pdd_access_token") == row.token) {
                                db.setConfig("pdd_access_token", "")
                            }
                            false
                        }
                    }
                    if (removed) PddWebSync.clear(row.webProfile, row.uid)
                    reloadCreds()
                }
            },
        )
    }

    profile?.let { name ->
        PddWebLogin(name, qr, onDismiss = { profile = null }) { result ->
            profile = null
            results = listOf(result)
            resultsNote = "登录成功，已同步 ${result.parcels} 个包裹、${result.withCode} 个取件码。可返回首页查看或继续添加账号。"
            scope.launch {
                reloadCreds()
                statusLine = resultsNote
            }
        }
    }
}

@Composable
private fun PddCredentialRow(row: CredentialRow, onDelete: () -> Unit) {
    val c = Tokens.colors
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = row.label.ifEmpty { "未命名" },
                    style = Type.bodyStrong,
                    color = c.ink,
                    maxLines = 1,
                )
                Spacer(Modifier.width(6.dp))
                val kindLabel = when {
                    row.webProfile.isNotEmpty() -> "免 Root 网页"
                    PddStandalone.isHookAppKind(row.kind) -> "App 同步"
                    row.kind.startsWith("h5", ignoreCase = true) -> "H5 备用"
                    row.kind == "manual" -> "手动导入"
                    else -> row.kind.ifEmpty { "未知来源" }
                }
                MetaChip(
                    text = kindLabel,
                    color = if (PddStandalone.isHookAppKind(row.kind)) c.success else c.inkSoft,
                    container = if (PddStandalone.isHookAppKind(row.kind)) c.successSoft else c.surfaceAlt,
                )
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = buildString {
                    append("uid 尾号 ").append(row.uid.takeLast(4))
                    append(" · ")
                    append("登录于 ")
                    append(fmt.format(Date(row.updatedAt)))
                },
                style = Type.caption,
                color = c.inkFaint,
            )
        }
        Spacer(Modifier.width(8.dp))
        RowAction(label = "删除凭证", color = c.danger, onClick = onDelete)
    }
}
