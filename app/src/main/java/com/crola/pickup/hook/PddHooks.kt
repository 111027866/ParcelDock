package com.crola.pickup.hook

import android.util.Log
import com.crola.pickup.PickupModule
import com.crola.pickup.core.Capture
import com.crola.pickup.core.StoreClient
import com.crola.pickup.model.AccountInfo
import com.xunmeng.pinduoduo.secure.SecureNative
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import org.json.JSONArray
import org.json.JSONObject

/**
 * Hook installer for 拼多多 (com.xunmeng.pinduoduo, v8.28.0 / v8.34.0+).
 *
 * Hook points (see recon/pdd.md):
 *  - CommonCallback.parseResponseString / parseResponseStringWrapper (all HttpCall JSON bodies)
 *  - qx1.o.i2(JSONArray) order-page pickup-code Lego card
 *  - q1.e.j(...) / q1.e.k(...) login event. The hot UID getter is never intercepted.
 *
 * Obfuscated names (q1.e, qx1.o) vary across PDD releases; every hook is installed
 * independently and a missing class only logs a warning.
 */
object PddHooks {
    private const val TAG = PickupModule.TAG
    private const val APP = "pdd"

    private const val CB_CLASS = "com.xunmeng.pinduoduo.basekit.http.callback.CommonCallback"
    private const val CARD_HOLDER = "qx1.o"
    private const val PDD_USER = "q1.e"
    private const val PDD_USER_ADAPTER = "com.xunmeng.pinduoduo.adapter_sdk.utils.PDDUser"

    @Volatile private var userXMethod: java.lang.reflect.Method? = null
    @Volatile private var userDMethod: java.lang.reflect.Method? = null
    @Volatile private var userRMethod: java.lang.reflect.Method? = null
    @Volatile private var cachedUid: String = ""
    @Volatile private var cachedToken: String = ""
    @Volatile private var cachedNick: String = ""

    private val inSessionRead = object : ThreadLocal<Boolean>() {
        override fun initialValue(): Boolean = false
    }

    private val pddWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "pickup-pdd").apply { isDaemon = true }
    }

    private fun isUsableAppUa(ua: String): Boolean {
        val t = ua.trim()
        if (t.isEmpty() || t.equals("android/okhttp", ignoreCase = true)) return false
        return t.contains("Pinduoduo", true) || t.contains("phh_android", true) || t.contains("Mozilla", true)
    }

    fun install(module: XposedModule, cl: ClassLoader) {
        val done = ArrayList<String>()
        done += hookCallbacks(module, cl)
        // No process-wide Gson or JSONObject hooks: product/SKU rendering also uses those parsers.
        done += hookCard(module, cl)
        done += hookAccount(module, cl)
        StoreClient.addAppReadyListener { ensureBroker(module, cl) }
        module.log(Log.INFO, TAG, "PddHooks installed: $done")
    }

    private const val BROKER_ACTION = "io.github.ldxm666.parceldock.action.PDD_LOGIN_REQ"
    private const val BROKER_RESULT_KEY = "pdd_login_result"
    private const val SYNC_BROKER_RESULT_KEY = "pdd_sync_result"
    private val brokerStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var appCl: ClassLoader? = null

    /**
     * In-process PDD broker (main process only):
     *  - kind="api_sync": uses the user's own installed PDD process + SecureNative + live App
     *    AccessToken to pull unreceived/all orders, /order/{sn}/shipping, /api/express/cabinet/{sn}
     *    and trackbox packages automatically when standalone direct HTTP cannot reach PDD.
     *  - kind="sms"/"login": experimental login broker.
     */
    private fun ensureBroker(module: XposedModule, cl: ClassLoader) {
        appCl = cl
        if (!brokerStarted.compareAndSet(false, true)) return
        try {
            val ctx = StoreClient.context() ?: throw IllegalStateException("no context")
            val filter = android.content.IntentFilter(BROKER_ACTION)
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: android.content.Context, intent: android.content.Intent) {
                    val kind = intent.getStringExtra("kind") ?: "sms"
                    val mobile = intent.getStringExtra("mobile") ?: ""
                    val code = intent.getStringExtra("code") ?: ""
                    val reqId = intent.getStringExtra("id") ?: ""
                    val rawBody = intent.getStringExtra("body") ?: ""
                    val clean = intent.getBooleanExtra("clean", false)
                    module.log(Log.INFO, TAG, "broker request received kind=$kind")
                    Thread {
                        if (kind == "api_sync") {
                            val result = try {
                                brokerApiSync(module, ctx)
                            } catch (t: Throwable) {
                                "error=${t.javaClass.simpleName}:${t.message}"
                            }
                            module.log(Log.INFO, TAG, "broker api_sync finished: $result")
                            StoreClient.pushConfigValue(SYNC_BROKER_RESULT_KEY, "$reqId|$result")
                        } else {
                            val result = try {
                                brokerLogin(ctx, kind, mobile, code, rawBody, clean)
                            } catch (t: Throwable) {
                                "error=${t.javaClass.simpleName}:${t.message}"
                            }
                            module.log(Log.INFO, TAG, "broker request finished")
                            StoreClient.pushConfigValue(BROKER_RESULT_KEY, "$reqId|$result")
                        }
                    }.start()
                }
            }
            StoreClient.registerModuleReceiver(ctx, receiver, filter)
            module.log(Log.INFO, TAG, "login/sync broker registered")
        } catch (t: Throwable) {
            brokerStarted.set(false)
            module.log(Log.WARN, TAG, "login broker skipped: $t")
        }
    }

    /**
     * Calls the PDD app's own SecureNative (app class loader) from inside the PDD process.
     * Using the host app's own native library avoids version skew against newer PDD releases.
     */
    private fun appSecureCall(method: String, ctx: android.content.Context, arg: Any?, arg2: Any? = null): Any? {
        val cl = appCl ?: return null
        return try {
            val c = Class.forName("com.xunmeng.pinduoduo.secure.SecureNative", false, cl)
            when (method) {
                "o" -> c.getMethod("o", android.content.Context::class.java, java.lang.Long::class.java, String::class.java)
                    .invoke(null, ctx, arg, arg2)
                "b" -> c.getMethod("b", android.content.Context::class.java, java.lang.Long::class.java)
                    .invoke(null, ctx, arg)
                "sdr" -> c.getMethod("sdr", android.content.Context::class.java, java.util.Map::class.java)
                    .invoke(null, ctx, arg)
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun brokerApiSync(module: XposedModule, ctx: android.content.Context): String {
        val (uidRead, tokRead, _) = readAppSession(fallbackUid = cachedUid, allowInvokeX = true)
        val uid = uidRead.ifEmpty { cachedUid }
        val tok = tokRead.ifEmpty { cachedToken }.ifEmpty { StoreClient.remoteValue("pdd_access_token").trim() }
        if (tok.isEmpty()) return "no_token"
        val etag = StoreClient.remoteValue("pdd_etag").trim()
        val ts = pddRealTime()
        val anti = try {
            (appSecureCall("o", ctx, java.lang.Long.valueOf(ts), etag.ifEmpty { "dummy" }) as? String)
                ?.takeIf { it.isNotEmpty() }
                ?: (appSecureCall("b", ctx, java.lang.Long.valueOf(ts)) as? String)
                ?.takeIf { it.isNotEmpty() }
                ?: SecureNative.o(ctx, java.lang.Long.valueOf(ts), etag.ifEmpty { "dummy" })
        } catch (_: Throwable) {
            ""
        }
        val baseHeaders = LinkedHashMap<String, String>()
        baseHeaders["Content-Type"] = "application/json;charset=UTF-8"
        baseHeaders["Referer"] = "Android"
        baseHeaders["AccessToken"] = tok
        if (etag.isNotEmpty()) baseHeaders["ETag"] = etag
        StoreClient.remoteValue("pdd_lat").trim().takeIf { it.isNotEmpty() }?.let { baseHeaders["lat"] = it }
        val storedUa = StoreClient.remoteValue("pdd_ua").trim()
        baseHeaders["User-Agent"] = if (isUsableAppUa(storedUa)) storedUa else "Pinduoduo/8.28.0"
        baseHeaders["x-pdd-info"] = StoreClient.remoteValue("pdd_x_pdd_info").trim()
            .ifEmpty { "bold_free=&bold_product=&front=0&tz=&ccy=" }
        baseHeaders["x-app-ui"] = StoreClient.remoteValue("pdd_x_app_ui").trim().ifEmpty { "dm=light&zm=1" }
        if (anti.isNotEmpty()) baseHeaders["anti-token"] = anti

        fun httpCall(method: String, path: String, body: JSONObject?): Pair<Int, String> {
            val conn = (java.net.URL("https://api.pinduoduo.com" + path).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10_000
                readTimeout = 15_000
                doOutput = body != null
            }
            return try {
                baseHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                if (body != null) {
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..399) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                code to text
            } catch (t: Throwable) {
                -1 to (t.message ?: t.javaClass.simpleName)
            } finally {
                conn.disconnect()
            }
        }

        val orderSns = LinkedHashSet<String>()
        var orderCount = 0
        for (tab in listOf("unreceived", "all")) {
            val body = JSONObject().apply {
                put("size", "20")
                put("offset", "0")
                put("type", tab)
                put("key_word", "")
                put("page_from", 0)
                put("front_env", 3)
                put("pay_extend_map", JSONObject())
                put("lego_cached_template", JSONObject())
                put("enabled_dark_mode", "2")
            }
            val (code, text) = httpCall("POST", "/api/aristotle/order_list_v4?type=$tab", body)
            if (code in 200..399 && text.startsWith("{")) {
                handle(module, "broker.orders.$tab", text)
                runCatching {
                    val root = JSONObject(text)
                    fun collectArr(arr: JSONArray?) {
                        if (arr == null) return
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            orderCount++
                            val sn = o.optString("order_sn").trim()
                            val completed = o.optInt("status", -1) == 4 || o.optInt("combined_order_status", -1) == 4
                            val hasHint = o.optJSONObject("express_hint")?.optString("message").orEmpty().isNotBlank()
                            if (sn.isNotEmpty() && (tab == "unreceived" || !completed || hasHint)) {
                                orderSns.add(sn)
                            }
                        }
                    }
                    collectArr(root.optJSONArray("orders"))
                    collectArr(root.optJSONObject("result")?.optJSONArray("orders"))
                    val tabs = root.optJSONObject("express_tab")?.optJSONArray("tab_list")
                    if (tabs != null) {
                        for (ti in 0 until tabs.length()) {
                            collectArr(tabs.optJSONObject(ti)?.optJSONArray("orders"))
                        }
                    }
                }
            }
        }
        var detailCount = 0
        for (sn in orderSns.take(15)) {
            val encSn = java.net.URLEncoder.encode(sn, "UTF-8")
            val encUid = java.net.URLEncoder.encode(uid, "UTF-8")
            val (sc, st) = httpCall("GET", "/order/$encSn/shipping?query_type=1&pdduid=$encUid", null)
            if (sc in 200..399 && st.startsWith("{")) {
                detailCount++
                handle(module, "broker.shipping", st)
            }
            val (cc, ct) = httpCall("GET", "/api/express/cabinet/$encSn?enabled_dark_mode=2", null)
            if (cc in 200..399 && ct.startsWith("{")) {
                handle(module, "broker.cabinet", ct)
            }
        }
        val (tc, tt) = httpCall("POST", "/api/express_trackbox/list/cabinet/package", JSONObject().put("entry_source", 1))
        if (tc in 200..399 && tt.startsWith("{")) handle(module, "broker.trackbox", tt)
        val (stc, stt) = httpCall(
            "POST",
            "/api/express_trackbox/station/package",
            JSONObject().put("entry_source", "APP").put("page", 1).put("size", 20),
        )
        if (stc in 200..399 && stt.startsWith("{")) handle(module, "broker.station", stt)
        return "ok orders=$orderCount active=${orderSns.size} details=$detailCount"
    }

    /** PDD's TimeStamp.getRealLocalTimeV2(): device time minus NTP compensation. */
    private fun pddRealTime(): Long {
        return try {
            val cl = appCl ?: return System.currentTimeMillis()
            val c = Class.forName("com.xunmeng.pinduoduo.basekit.util.TimeStamp", false, cl)
            (c.getMethod("getRealLocalTimeV2").invoke(null) as Number).toLong()
        } catch (_: Throwable) {
            System.currentTimeMillis()
        }
    }

    private fun brokerLogin(
        ctx: android.content.Context, kind: String, mobile: String, code: String,
        rawBody: String = "", clean: Boolean = false,
    ): String {
        val path: String
        val body: org.json.JSONObject
        if (kind == "login") {
            path = "/api/sigerus/login_mobile"
            body = org.json.JSONObject().apply {
                put("mobile", mobile)
                put("code", code)
                put("login_app_id", 5)
                put("is_force_login_slave_account", false)
                put("support_enhance_type", 3)
            }
        } else {
            path = "/api/sigerus/mobile/code/request"
            // Exact shape the app itself posts (captured 20:34 from PDD 8.28.0):
            // request_times, send_voice_code, mobile, touchevent, country_id, tel_code.
            body = org.json.JSONObject().apply {
                put("request_times", 1)
                put("send_voice_code", false)
                put("mobile", mobile)
                val te = com.crola.pickup.standalone.pdd.PddSigner.touchEvent()
                if (te.isNotEmpty()) put("touchevent", te)
                put("country_id", "1")
                put("tel_code", "86")
            }
        }
        val bodyBytes = if (rawBody.isNotEmpty()) rawBody.toByteArray(Charsets.UTF_8)
            else body.toString().toByteArray(Charsets.UTF_8)
        // PDD signs with TimeStamp.getRealLocalTimeV2() (NTP compensation), not raw device time.
        val ts = pddRealTime()
        val etag = StoreClient.remoteValue("pdd_etag")
        val anti = try {
            appSecureCall("b", ctx, java.lang.Long.valueOf(ts)) as? String
                ?: SecureNative.b(ctx, java.lang.Long.valueOf(ts))
        } catch (_: Throwable) {
            ""
        }
        val map = HashMap<String, Any?>()
        map["f"] = java.lang.Integer.valueOf(20)
        map["ul"] = path
        map["bd"] = bodyBytes
        map["st"] = ts.toString()
        map["et"] = etag
        map["ac"] = null
        map["ck"] = null
        val sdr: Map<*, *>? = try {
            (appSecureCall("sdr", ctx, map) as? Map<*, *>) ?: SecureNative.sdr(ctx, map)
        } catch (_: Throwable) {
            null
        }
        val h = LinkedHashMap<String, String>()
        h["Content-Type"] = "application/json;charset=UTF-8"
        h["Referer"] = "Android"
        StoreClient.remoteValue("pdd_lat").takeIf { it.isNotEmpty() }?.let { h["lat"] = it }
        etag.takeIf { it.isNotEmpty() }?.let { h["ETag"] = it }
        StoreClient.remoteValue("pdd_x_pdd_info").takeIf { it.isNotEmpty() }?.let { h["x-pdd-info"] = it }
        StoreClient.remoteValue("pdd_x_app_ui").takeIf { it.isNotEmpty() }?.let { h["x-app-ui"] = it }
        StoreClient.remoteValue("pdd_ua").takeIf { it.isNotEmpty() }?.let { h["User-Agent"] = it }
        if (!clean) {
            StoreClient.remoteValue("pdd_cookie").takeIf { it.isNotEmpty() }?.let { h["Cookie"] = it }
            StoreClient.remoteValue("pdd_access_token").takeIf { it.isNotEmpty() }?.let { h["AccessToken"] = it }
        }
        if (anti.isNotEmpty()) h["anti-token"] = anti
        if (sdr != null) {
            val sdrCode = (sdr["code"] as? Number)?.toInt() ?: -1
            val xp1 = if (sdrCode == 0) sdr["x-p1"]?.toString().orEmpty() else ""
            if (xp1.isNotEmpty()) h["x-p1"] = xp1
            val xpt = buildString {
                append("t=0")
                for (k in sdr.keys) {
                    val key = k?.toString() ?: continue
                    if (key.startsWith("x-p") && key.endsWith("-t")) {
                        append("&").append(key).append("=").append(sdr[k]?.toString() ?: "")
                    }
                }
            }
            h["x-p-t"] = xpt
        }
        try {
            val raw = StoreClient.remoteValue("pdd_headers")
            if (raw.isNotEmpty()) {
                val extra = org.json.JSONObject(raw)
                for (k in extra.keys()) {
                    if (k in h || k.equals("Cookie", true) || k.equals("AccessToken", true) ||
                        k.equals("anti-token", true) || k.equals("x-p-t", true) || k.equals("x-p1", true) ||
                        k.equals("ETag", true) || k.equals("lat", true)
                    ) continue
                    val v = extra.optString(k)
                    if (v.isNotEmpty()) h[k] = v
                }
            }
        } catch (_: Throwable) {
        }
        val r = com.crola.pickup.standalone.pdd.PddSigner.postRaw(path, bodyBytes, h)
        return "http=${r.code} antiLen=${anti.length} sdr=${sdr?.get("code")} body=${r.text.take(400)}"
    }

    private val lastPddIdentityRef = java.util.concurrent.atomic.AtomicReference("")
    private val responses = PddResponseQueue()

    private fun handle(module: XposedModule, source: String, text: String) {
        val hasIdentity = text.contains("identification_code")
        if (!hasIdentity && !com.crola.pickup.core.JsonScan.looksInteresting(text)) return
        val run = {
            if (hasIdentity) capturePassiveIdentityCode(module, text)
            Capture.onJson(APP, source, text) { msg -> module.log(Log.INFO, TAG, msg) }
        }
        val onMain = try {
            android.os.Looper.getMainLooper().isCurrentThread
        } catch (_: Throwable) {
            false
        }
        if (onMain) {
            pddWorker.execute {
                try {
                    run()
                } catch (_: Throwable) {
                }
            }
        } else {
            run()
        }
    }

    /** Passively captures PDD's outbound identity barcode from trackbox responses (never logs code). */
    private fun capturePassiveIdentityCode(module: XposedModule, text: String) {
        try {
            val root = JSONObject(text)
            val res = root.optJSONObject("result") ?: root
            val code = res.optString("identification_code", "").trim()
            if (code.length in 10..64 && lastPddIdentityRef.getAndSet(code) != code) {
                val expireMills = res.optLong("expire_mills", 600_000L).coerceIn(60_000L, 3_600_000L)
                val meta = JSONObject()
                    .put("identificationCode", code)
                    .put("expireMills", expireMills)
                    .toString()
                StoreClient.ingest(
                    com.crola.pickup.model.IngestPayload(app = APP, uid = "", pddIdentityJson = meta)
                )
                module.log(Log.INFO, TAG, "pdd identity code captured passively len=${code.length}")
            }
        } catch (_: Throwable) {
        }
    }

    private fun hookCallbacks(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        val cls = try {
            Class.forName(CB_CLASS, false, cl)
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "CommonCallback missing: $t")
            return out
        }
        for (name in arrayOf("parseResponseString", "parseResponseStringWrapper")) {
            try {
                val m = cls.getDeclaredMethod(name, String::class.java)
                module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                    val s = chain.getArg(0) as? String
                    if (s != null) {
                        val owner = cachedUid
                        responses.offer(s) { body ->
                            if (owner == cachedUid) handle(module, "callback.$name", body)
                        }
                    }
                    chain.proceed()
                }
                out.add("cb.$name")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "hook CommonCallback.$name skipped: $t")
            }
        }
        return out
    }

    private fun hookCard(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        try {
            val cls = Class.forName(CARD_HOLDER, false, cl)
            val m = cls.getDeclaredMethod("i2", JSONArray::class.java)
            module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val arr = chain.getArg(0) as? JSONArray
                if (arr != null && arr.length() in 1..100) {
                    val owner = cachedUid
                    responses.offer(arr.toString()) { body ->
                        if (owner == cachedUid) handle(module, "card.i2", body)
                    }
                }
                chain.proceed()
            }
            out.add("card.i2(JSONArray)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "pickup card hook skipped: $t")
        }
        return out
    }

    private fun hookAccount(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        val userCls = try {
            Class.forName(PDD_USER, false, cl)
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "PDD user class missing: $t")
            null
        }
        val adapterUserCls = try {
            Class.forName(PDD_USER_ADAPTER, false, cl)
        } catch (_: Throwable) {
            null
        }
        fun staticStringGetter(cls: Class<*>?, vararg names: String): java.lang.reflect.Method? {
            if (cls == null) return null
            for (name in names) {
                val m = try {
                    cls.getDeclaredMethod(name)
                } catch (_: Throwable) {
                    null
                }
                if (m != null &&
                    java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                    m.returnType == String::class.java
                ) {
                    return m
                }
            }
            return null
        }
        // PDD v8.28.0 uses q1.e.{D, R, X}, while v8.34.0 shifted them to q1.e.{F, T, Z}
        // (with D/R/X now returning long/int/q1.f). Prefer the unobfuscated adapter_sdk
        // getters for uid/nickname and verify static String return types on q1.e fallbacks.
        userDMethod = staticStringGetter(userCls, "D", "F")
        userRMethod = staticStringGetter(adapterUserCls, "getNickName") ?: staticStringGetter(userCls, "R", "T")
        userXMethod = staticStringGetter(adapterUserCls, "getUserUid") ?: staticStringGetter(userCls, "X", "Z")
        if (userCls != null) {
            try {
                val loginParams = arrayOf<Class<*>>(
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    java.lang.Boolean.TYPE,
                )
                val loginMethod = arrayOf("j", "k").firstNotNullOfOrNull { name ->
                    try {
                        userCls.getDeclaredMethod(name, *loginParams).takeIf {
                            java.lang.reflect.Modifier.isStatic(it.modifiers) && it.returnType == java.lang.Void.TYPE
                        }
                    } catch (_: NoSuchMethodException) {
                        null
                    }
                } ?: userCls.declaredMethods.firstOrNull { m ->
                    val mod = m.modifiers
                    java.lang.reflect.Modifier.isStatic(mod) &&
                        java.lang.reflect.Modifier.isSynchronized(mod) &&
                        m.returnType == java.lang.Void.TYPE &&
                        m.parameterTypes.contentEquals(loginParams)
                } ?: throw NoSuchMethodException("q1.e.j/k(String, String, String, String, boolean)")
                module.hook(loginMethod).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                    val r = chain.proceed()
                    // (access_token, uid, uin, login_time, bool) — never log access_token.
                    val tokenArg = (chain.getArg(0) as? String).orEmpty().trim()
                    val uidArg = (chain.getArg(1) as? String).orEmpty().trim()
                    val uinArg = (chain.getArg(2) as? String).orEmpty().trim()
                    val uid = uidArg.ifEmpty { cachedUid }.ifEmpty { uinArg }
                    if (uid.isNotEmpty()) cachedUid = uid
                    if (tokenArg.isNotEmpty()) cachedToken = tokenArg
                    if (uid.isNotEmpty() || tokenArg.isNotEmpty()) {
                        scheduleSessionSync(module, uid, explicitToken = tokenArg)
                    }
                    r
                }
                out.add("q1.e.${loginMethod.name}(login)")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "q1.e login hook skipped: $t")
            }
        }
        // Account supplier: pure lock-free in-memory read (never recurses into q1.e.X() or does
        // disk I/O on caller threads).
        Capture.accountSupplier = {
            val uid = cachedUid
            if (uid.isEmpty()) null else AccountInfo(APP, uid, cachedNick, "")
        }
        // Proactive startup sync: after PDD finishes boot, read the logged-in account + live App
        // AccessToken on pddWorker and push to ParcelDock (zero kickout, zero main-thread work).
        StoreClient.addAppReadyListener {
            pddWorker.execute {
                try {
                    Thread.sleep(1500L)
                    syncSessionNow(module, fallbackUid = cachedUid, explicitToken = cachedToken, allowInvokeX = true)
                } catch (_: Throwable) {
                }
            }
        }
        out.add("pddSession.proactive")
        return out
    }

    private fun scheduleSessionSync(module: XposedModule, fallbackUid: String, explicitToken: String = "") {
        pddWorker.execute {
            try {
                syncSessionNow(
                    module = module,
                    fallbackUid = fallbackUid,
                    explicitToken = explicitToken,
                    allowInvokeX = fallbackUid.isEmpty() && cachedUid.isEmpty(),
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun syncSessionNow(
        module: XposedModule,
        fallbackUid: String,
        explicitToken: String = "",
        allowInvokeX: Boolean = false,
    ) {
        val logger: (String) -> Unit = { msg -> module.log(Log.INFO, TAG, msg) }
        val (uid, tokRead, nick) = readAppSession(fallbackUid = fallbackUid, allowInvokeX = allowInvokeX)
        val effUid = uid.ifEmpty { fallbackUid }.ifEmpty { cachedUid }
        val effTok = explicitToken.ifEmpty { tokRead }.ifEmpty { cachedToken }
        if (effUid.isNotEmpty()) cachedUid = effUid
        if (effTok.isNotEmpty()) cachedToken = effTok
        if (nick.isNotEmpty()) cachedNick = nick
        if (effUid.isNotEmpty()) {
            Capture.onAccount(APP, effUid, cachedNick, "", logger = logger)
            if (effTok.isNotEmpty()) {
                Capture.onCredential(APP, effUid, effTok, "pdd_access_token", logger)
            }
        }
    }

    /**
     * Reads `(uid, accessToken, nickname)` from PDD's in-memory user getters (adapter_sdk
     * `PDDUser` / `q1.e`, with UID getter invoked ONLY when [allowInvokeX] is true and guarded
     * against re-entrancy), falling back to plaintext `pinUserFile` only when memory lacks uid
     * or token.
     */
    private fun readAppSession(
        fallbackUid: String = "",
        allowInvokeX: Boolean = false,
    ): Triple<String, String, String> {
        if (inSessionRead.get() == true) {
            return Triple(fallbackUid.ifEmpty { cachedUid }, cachedToken, cachedNick)
        }
        inSessionRead.set(true)
        return try {
            var uid = fallbackUid.ifEmpty { cachedUid }
            if (uid.isEmpty() && allowInvokeX) {
                uid = try {
                    (userXMethod?.invoke(null) as? String).orEmpty().trim()
                } catch (_: Throwable) {
                    ""
                }
            }
            var tok = try {
                (userDMethod?.invoke(null) as? String).orEmpty().trim()
            } catch (_: Throwable) {
                ""
            }
            val nick = try {
                (userRMethod?.invoke(null) as? String).orEmpty().trim()
            } catch (_: Throwable) {
                ""
            }
            if (uid.isEmpty() || tok.isEmpty()) {
                val pinData = readPinUserFile()
                if (uid.isEmpty()) uid = pinData?.first.orEmpty()
                if (tok.isEmpty()) tok = pinData?.second.orEmpty()
            }
            Triple(uid, tok, nick)
        } finally {
            inSessionRead.set(false)
        }
    }

    /** Reads PDD's plaintext pinUserFile ({access_token, uid, uin}) from inside the app process. */
    private fun readPinUserFile(): Pair<String, String>? {
        return try {
            val ctx = StoreClient.context() ?: return null
            val f = java.io.File(ctx.filesDir, "pinUserFile")
            if (!f.exists() || f.length() > 4096) return null
            val o = org.json.JSONObject(f.readText())
            val token = o.optString("access_token")
            val uid = o.optString("uid")
            if (token.isEmpty()) null else (uid to token)
        } catch (_: Throwable) {
            null
        }
    }


}
