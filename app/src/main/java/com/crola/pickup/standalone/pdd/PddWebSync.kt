package com.crola.pickup.standalone.pdd

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebSettings
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.model.Parcel
import com.crola.pickup.standalone.WebProfiles
import com.crola.pickup.store.CredentialRow
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.PickupDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Browser sign-ins never enter the App order, signing, phone-binding or Hook paths. */
internal object PddWebSync {
    const val ORIGIN = "https://m.pinduoduo.net"
    const val HOME = "$ORIGIN/mdkd/package?tab=ID_CODE"
    const val LOGIN = "$ORIGIN/login.html?from=https%3A%2F%2Fm.pinduoduo.net%2Fmdkd%2Fpackage%3Ftab%3DID_CODE"
    const val SHARED = "pdd_system_browser"
    private const val PREFIX = "parceldock_pdd_web_"
    private const val EXPIRED = "网页登录已失效，请重新扫码授权"
    private const val CHANGED = "账号已变更，请重新登录"
    private const val UNAVAILABLE = "网页未返回包裹数据，请在拼多多页面检查登录或验证提示"

    fun newProfile() = if (WebProfiles.supported()) PREFIX + UUID.randomUUID() else SHARED

    fun allowed(url: String?, loginOnly: Boolean = false): Boolean = runCatching {
        val uri = URI(url ?: return false)
        if (uri.scheme != "https" || uri.rawUserInfo != null || uri.port !in listOf(-1, 443)) return false
        if (loginOnly) uri.host == "m.pinduoduo.net" && uri.rawPath == "/login.html"
        else uri.host in setOf("m.pinduoduo.net", "mobile.yangkeduo.com", "mobile.pinduoduo.com")
    }.getOrDefault(false)

    /** Never associate a token from one domain/profile with the user id of another. */
    fun owner(header: String): String? {
        if (header.length > 32_768 || header.any { it == '\r' || it == '\n' }) return null
        val pairs = header.split(';').map { it.trim() }
        if (pairs.singleOrNull { it.startsWith("PDDAccessToken=") }
                ?.substringAfter('=')?.takeIf { it.isNotBlank() && it != "null" } == null) return null
        return pairs.singleOrNull { it.startsWith("pdd_user_id=") }?.substringAfter('=')
            ?.takeIf { it.matches(Regex("[1-9][0-9]{0,31}")) }
    }

    // ProfileStore is a UI-thread API. Requests and CookieManager.getCookie run on the IO worker.
    fun manager(profile: String): CookieManager? = when {
        profile == SHARED -> CookieManager.getInstance()
        profile.startsWith(PREFIX) -> WebProfiles.cookieManager(profile)
        else -> null
    }

    /** Called on main after a profile is unlinked. Never clear the system-wide shared jar. */
    fun clear(profile: String, uid: String? = null) {
        val cm = manager(profile) ?: return
        if (profile != SHARED) {
            cm.removeAllCookies { cm.flush() }
            return
        }
        val current = owner(cm.getCookie(ORIGIN).orEmpty())
        if (uid != null && current != uid) return
        for (key in listOf("PDDAccessToken", "pdd_user_id", "pdd_user_uin")) {
            for (domain in listOf("", "; Domain=pinduoduo.net")) {
                cm.setCookie(ORIGIN, "$key=; Path=/; Max-Age=0; Secure; HttpOnly$domain")
            }
        }
        cm.flush()
    }

    enum class Query(val endpoint: String, val body: String) {
        CABINET("list/cabinet/package", """{"entry_source":1}"""),
        STATION("station/package", """{"entry_source":"APP","page":1,"size":20}"""),
        IDENTITY("generate_identification_code", """{"entry_source":"APP"}"""),
        ORDERS("aristotle/order_list_v4?type=all", """{"size":"20","offset":"0","type":"all","key_word":"","page_from":0}""");

        val url get() = if (this == ORDERS) "$ORIGIN/proxy/api/api/$endpoint"
            else "$ORIGIN/proxy/api/api/express_trackbox/$endpoint"
    }

    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()
    }

    internal class WebError(val reason: String, val stop: Boolean = false) : IOException(reason)

    internal fun result(query: Query, status: Int, json: JSONObject?): JSONObject {
        val code = json?.optInt("error_code", 0) ?: 0
        if (status == 401 || code == 40001) throw WebError(EXPIRED, true)
        if (status == 403 || status == 429 || status in 300..399 || code == 54011)
            throw WebError("请在拼多多网页完成验证后重试", true)
        if (status !in 200..299 || json == null || code != 0 || !json.optBoolean("success", true))
            throw WebError(UNAVAILABLE)
        if (query == Query.ORDERS) {
            if (json.has("orders") || json.optJSONObject("result")?.has("orders") == true ||
                json.has("express_tab")) return json
            throw WebError(UNAVAILABLE)
        }
        val data = json.optJSONObject("result") ?: throw WebError(UNAVAILABLE)
        // The official empty cabinet response may only contain count=0.
        if (query != Query.IDENTITY && data.optInt("count", -1) == 0) {
            if (query == Query.CABINET && !data.has("combine_list")) data.put("combine_list", org.json.JSONArray())
            if (query == Query.STATION && !data.has("package_list")) data.put("package_list", org.json.JSONArray())
        }
        val valid = when (query) {
            Query.CABINET -> data.optJSONArray("combine_list") != null
            Query.STATION -> listOf("package_list", "waiting_list", "package_in_list", "wait_pickup_list",
                "in_station_list", "package_out_list").any { data.optJSONArray(it) != null }
            Query.IDENTITY -> data.optString("identification_code").matches(Regex("dd[0-9]{20,32}"))
            Query.ORDERS -> false
        }
        if (!valid) throw WebError(UNAVAILABLE)
        return data
    }

    private fun request(ctx: Context, row: CredentialRow, query: Query): JSONObject {
        val cm = runBlocking(Dispatchers.Main.immediate) { manager(row.webProfile) } ?: throw WebError(EXPIRED, true)
        val cookies = cm.getCookie(query.url).orEmpty()
        if (owner(cookies) != row.uid) throw WebError(EXPIRED, true)
        val request = Request.Builder().url(query.url)
            .header("Origin", ORIGIN).header("Referer", HOME)
            .header("Cookie", cookies).header("User-Agent", WebSettings.getDefaultUserAgent(ctx))
            .post(query.body.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return client.newCall(request).execute().use { response ->
            val raw = response.peekBody(2_000_000L).string()
            val json = runCatching { JSONObject(raw) }.getOrNull()
            val data = result(query, response.code, json)
            if (owner(cm.getCookie(query.url).orEmpty()) != row.uid) throw WebError(CHANGED, true)
            data
        }
    }

    data class Snapshot(val summary: PddStandalone.AccountFetch, val rows: List<Parcel>, val verified: Boolean)

    fun sync(ctx: Context, row: CredentialRow): PddStandalone.AccountFetch {
        val db = PickupDb.get(ctx)
        return store(db, row, read(ctx, row))
    }

    fun read(ctx: Context, row: CredentialRow): Snapshot =
        read(PickupDb.get(ctx), row) { request(ctx, row, it) }

    /** A station account can work without access to the shopping order list. */
    internal fun read(db: PickupDb, row: CredentialRow, load: (Query) -> JSONObject): Snapshot {
        val now = System.currentTimeMillis()
        val uid = row.uid
        val label = row.label.ifBlank { "拼多多 · ${uid.takeLast(4)}" }
        val parcels = mutableListOf<Parcel>()
        var verified = false
        var error = ""
        for (query in listOf(Query.CABINET, Query.STATION)) {
            try {
                val data = load(query)
                parcels += when (query) {
                    Query.CABINET -> PddStandalone.parseCabinet(data.getJSONArray("combine_list"), uid, label)
                    else -> PddStandalone.parseStation(db, data, uid, label, now)
                }
                verified = true
            } catch (e: WebError) {
                error = e.reason
                if (e.stop) {
                    if (e.reason == EXPIRED || e.reason == CHANGED) {
                        verified = false
                        parcels.clear()
                    }
                    break
                }
            } catch (_: IOException) {
                error = "网络连接失败，请稍后重试"
            }
        }
        val stationRows = ParcelFields.combine(parcels)
        val orders = if (verified && error.isBlank()) {
            try {
                PddStandalone.extractOrdersFromResponse(load(Query.ORDERS)).orders
            } catch (e: WebError) {
                if (e.reason == EXPIRED || e.reason == CHANGED) {
                    return Snapshot(PddStandalone.AccountFetch(uid, label, 0, 0, 0, 0, e.reason), emptyList(), false)
                }
                error = e.reason
                emptyList()
            } catch (_: Exception) {
                error = "已同步驿站，商品信息暂不可用"
                emptyList()
            }
        } else emptyList()
        val rows = PddWebDetails.enrich(stationRows, orders, uid, label, now)
        val summary = PddStandalone.AccountFetch(uid, label, orders.size, rows.count { it.trackingNo.isNotEmpty() }, rows.size,
            rows.count { it.pickupCode.isNotEmpty() }, error)
        return Snapshot(summary, rows, verified)
    }

    fun store(db: PickupDb, row: CredentialRow, snapshot: Snapshot): PddStandalone.AccountFetch {
        require(snapshot.summary.uid == row.uid && snapshot.rows.all { it.accountUid == row.uid })
        if (!snapshot.verified) return snapshot.summary
        val current = db.withPddWebLogin(row) {
            if (snapshot.rows.isNotEmpty()) PddStandalone.storeMerged(db, row.uid, row.label, snapshot.rows)
        }
        if (!current) return PddStandalone.AccountFetch(row.uid, row.label, 0, 0, 0, 0, CHANGED)
        return snapshot.summary
    }

    fun identity(ctx: Context, row: CredentialRow): PddStandalone.IdentityCodeResult {
        val db = PickupDb.get(ctx)
        return try {
            val value = request(ctx, row, Query.IDENTITY)
            val code = value.getString("identification_code")
            val ttl = value.optLong("expire_mills", 600_000).coerceAtMost(600_000)
            if (ttl <= 0) throw WebError("出库码已过期")
            val until = System.currentTimeMillis() + ttl
            if (!db.withPddWebLogin(row) { db.savePddIdentity(code, until, row.uid) }) throw WebError(CHANGED)
            IngestHandler.notifyDataChanged(ctx)
            PddStandalone.IdentityCodeResult(true, code, until)
        } catch (e: Exception) {
            PddStandalone.IdentityCodeResult(false, error = (e as? WebError)?.reason ?: "网页出库码暂不可用")
        }
    }
}
