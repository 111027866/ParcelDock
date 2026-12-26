package com.crola.pickup.standalone.cainiao

import android.content.Context
import android.util.Log
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.PickupDb
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * End-to-end protocol step for the "built-in login" experiment:
 * cookie jar -> MTOP sign -> one list call (with a couple of data-shape fallbacks) -> [Parcel] list.
 *
 * API knowledge comes from the Cainiao 8.11.1207 smali recon:
 *  - mtop.cainiao.lpc.packageservice.querypackagedynlist.cn   (v1.0, pageSize/currentPage/appName...)
 *    The ".cn" route is only authorised for the Cainiao appKey. The H5 gateway accepts the
 *    suffix-less alias `...querypackagedynlist` with appKey 12574478 (verified: session-expired,
 *    i.e. the API exists and the sign passed) so that is what we call here.
 *  - mtop.cainiao.lpc.packageservice.user.package.count.query (v1.0) is used as a session probe.
 */
object CainiaoFetcher {

    private const val TAG = "PickupStandalone"

    const val API_LIST = "mtop.cainiao.lpc.packageservice.querypackagedynlist"
    const val API_LIST_VERSION = "1.0"
    const val API_SESSION = "mtop.cainiao.lpc.packageservice.user.package.count.query"
    /**
     * Real "my packages" list endpoint discovered in the app's H5 bundle
     * (pegasus page JS, `cnMtopRequest`). The app calls the `.cn` variant; the suffix-less
     * alias below is the one the Taobao H5 gateway authorises for a cookie2/web session
     * (verified: SUCCESS, data={currentPage,packages[],pageSize,totalPage}).
     */
    const val API_LIST_PDS = "mtop.cainiao.lpc.packageservice.queryPdsPackageDataList"
    const val API_LIST_LIGHTAPP = "mtop.cainiao.lpc.packageservice.querypackagelist.lightapp.get"
    const val API_MINIAPP_SEARCH = "mtop.cainiao.nbopen.miniapp.package.search"
    const val API_SEARCH = API_MINIAPP_SEARCH
    const val API_LOGISTICS_DETAIL = "mtop.cainiao.logisticsdetail.packages.pid.orderCode.mailNo.get"
    const val API_ADD_BATCH = "mtop.cainiao.lpc.packageinputservice.querypack.add.batch"
    const val API_VERIFY_MAILNO = "mtop.cainiao.nbpickup.recommend.checkmailnoverify"
    const val API_BY_MAILNO = "mtop.cainiao.lpc.packageservice.query.packageListByMailNo"

    private const val ENRICH_THROTTLE_MS = 3 * 60_000L
    private val lastEnrichAt = ConcurrentHashMap<String, Long>()
    private val snRegex = Regex("\"sn\"\\s*:\\s*\"(\\d{4,12})\"")

    data class WaybillLookup(
        val ok: Boolean,
        val cpCode: String = "",
        val parcel: Parcel? = null,
        val error: String = "",
    )

    data class EnrichResult(
        val updated: Boolean,
        val pickupCode: String = "",
        val stationName: String = "",
        val cpCode: String = "",
        val note: String = "",
    )

    data class Outcome(
        val auth: TaobaoAuth,
        val api: String,
        val version: String,
        val ret: String,
        val ok: Boolean,
        val parcels: List<Parcel>,
        val error: String?,
        val probes: List<String>,
        val tokenIssued: Boolean,
        val sessionCount: Int = -1,
        val listCount: Int = -1,
        val loginRejected: Boolean = false,
    )

    private fun rejectsSession(code: String) = listOf("SESSION", "LOGIN", "ACCESS_DENIED", "USER_VALIDATE", "ILLEGAL_ACCESS")
        .any { code.contains(it, ignoreCase = true) }

    private fun listVariants(): List<JSONObject> = listOf(
        JSONObject()
            .put("appName", "cainiao")
            .put("currentPage", 1)
            .put("pageSize", 20)
            .put("needTemporality", false)
            .put("needDynInfo", "")
            .put("packageIdList", ""),
        JSONObject().put("currentPage", 1).put("pageSize", 20),
        JSONObject(),
    )

    private fun accountPage(page: Int): JSONObject {
        val info = JSONObject().put("needFindTemporality", true).put("needAppointment", true)
        return JSONObject().put("pageSize", 40).put("currentPage", page)
            .put("needTemporality", true).put("needDynInfo", info.toString().replace('"', '\''))
    }

    fun fetch(auth: TaobaoAuth): Outcome {
        val client = MtopClient(auth.cookieHeader)
        val probes = ArrayList<String>()
        var error: String? = null
        var tokenIssued = false
        var sessionCount = -1
        var denied = false

        // Probe: tells us whether the cookie2 session is accepted, and warms _m_h5_tk if the
        // gateway wants to hand one out.
        try {
            val session = client.call(API_SESSION, "1.0", JSONObject())
            tokenIssued = tokenIssued || session.tokenIssued
            probes.add("session=${session.retCode.ifEmpty { "?" }}")
            sessionCount = session.json?.optJSONObject("data")?.optInt("result", -1) ?: -1
            denied = rejectsSession(session.retCode)
        } catch (t: Throwable) {
            error = t.javaClass.simpleName
            Log.w(TAG, "session probe threw: $error")
        }

        if (denied) return Outcome(auth, API_SESSION, "1.0", "登录已失效", false, emptyList(),
            "请重新登录淘宝", probes, tokenIssued, sessionCount, loginRejected = true)

        val found = ArrayList<Parcel>()
        var chosen: MtopResult? = null
        var pdsRet: String? = null
        var pdsOk = false
        var listCount = -1

        // Primary path: the real list endpoint (returns data.packages[]).
        try {
            val r = client.call(API_LIST_PDS, API_LIST_VERSION, accountPage(1))
            tokenIssued = tokenIssued || r.tokenIssued
            pdsRet = r.retText()
            denied = rejectsSession(r.retCode)
            pdsOk = r.ok && r.json?.optJSONObject("data")?.optJSONArray("packages") != null
            probes.add("pds=${r.retCode.ifEmpty { "?" }}")
            if (pdsOk) {
                val data = r.json?.optJSONObject("data")
                val totalPage = data?.optInt("totalPage", 1) ?: 1
                val firstPackages = data?.optJSONArray("packages")
                listCount = firstPackages?.length() ?: 0
                found.addAll(ParcelParser.parsePackageList(firstPackages, auth.uid, auth.label, System.currentTimeMillis()))
                var p = 2
                while (p <= totalPage && p <= 5) {
                    val rp = client.call(API_LIST_PDS, API_LIST_VERSION, accountPage(p))
                    tokenIssued = tokenIssued || rp.tokenIssued
                    if (!rp.ok) break
                    val list = rp.json?.optJSONObject("data")?.optJSONArray("packages") ?: break
                    listCount += list.length()
                    found.addAll(ParcelParser.parsePackageList(list, auth.uid, auth.label, System.currentTimeMillis()))
                    p++
                }
            }
        } catch (t: Throwable) {
            error = t.javaClass.simpleName
            Log.w(TAG, "pds list threw: $error")
        }

        // An empty successful list is a valid result. No additional requests on session errors.
        if (!denied && !pdsOk && found.isEmpty()) {
            for (variant in listVariants()) {
                try {
                    val r = client.call(API_LIST, API_LIST_VERSION, variant)
                    tokenIssued = tokenIssued || r.tokenIssued
                    chosen = r
                    probes.add("list=${r.retCode.ifEmpty { "?" }}")
                    if (r.ok) break
                    val code = r.retCode
                    // Data-shape retries only help for argument errors; session/token/auth failures
                    // will not change with a different body.
                    if (code.contains("SESSION") || code.contains("TOKEN") ||
                        code.contains("UNAUTHORIZED") || code.contains("AUTH") ||
                        code.contains("ACCOUNT")
                    ) break
                } catch (t: Throwable) {
                    error = t.javaClass.simpleName
                    Log.w(TAG, "list call threw: $error")
                    break
                }
            }
            if (chosen?.ok == true) {
                found.addAll(ParcelParser.parse(chosen.json, auth.uid, auth.label, System.currentTimeMillis()))
            }
        }

        val parcels = ParcelFields.combine(found)
        return Outcome(
            auth = auth,
            api = if (pdsOk) API_LIST_PDS else API_LIST,
            version = API_LIST_VERSION,
            ret = chosen?.retText() ?: pdsRet ?: "(no response)",
            ok = pdsOk || chosen?.ok == true,
            parcels = parcels,
            error = error,
            probes = probes,
            tokenIssued = tokenIssued,
            sessionCount = sessionCount,
            listCount = listCount,
            loginRejected = denied || rejectsSession(chosen?.retCode.orEmpty()),
        )
    }

    /**
     * Queries a single waybill through Taobao's Cainiao miniapp H5 MTOP flow:
     *   1) `nbopen.miniapp.package.search` to resolve `cpCode` (carrier code)
     *   2) `lpc.packageinputservice.querypack.add.batch` (`appName=TAOBAOMINIAPP`) to register it
     *   3) `nbpickup.recommend.checkmailnoverify` (`accountType=2`) with the full waybill number
     *      to unlock masked (`******`) pickup codes on privacy-number / non-Taobao parcels
     *   4) `lpc.packageservice.query.packageListByMailNo` -> `querypackagelist.lightapp.get` ->
     *      PDS `needTemporality=true` fallback to read `packageStation.authCode` /
     *      `feature2.stationOrderPickUpCode`.
     */
    fun lookupByMailNo(auth: TaobaoAuth, mailNo: String, cpCodeHint: String = ""): WaybillLookup {
        val cleanMail = ParcelFields.tracking(mailNo)
        if (cleanMail.isEmpty()) return WaybillLookup(false, error = "运单号无效")
        val client = MtopClient(auth.cookieHeader)
        var cpCode = cpCodeHint.trim().uppercase()
        var fallbackStation = ""
        var fallbackStatus = ""
        var fallbackCarrier = ""

        // 1. Resolve cpCode & summary via miniapp search.
        runCatching {
            val sr = client.call(API_SEARCH, "1.0", JSONObject().put("mailNo", cleanMail))
            if (sr.ok) {
                val outerData = sr.json?.optJSONObject("data")
                val innerData = outerData?.optJSONObject("data")
                val pkgInfo = innerData?.optJSONObject("packageInfo")
                    ?: outerData?.optJSONObject("packageInfo")
                val detected = listOf(
                    pkgInfo?.optString("partnerCode"),
                    innerData?.optString("partnerCode"),
                    outerData?.optString("partnerCode"),
                ).firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
                if (detected.isNotEmpty()) cpCode = detected.uppercase()
                if (pkgInfo != null) {
                    fallbackCarrier = pkgInfo.optString("partnerName").trim()
                    fallbackStatus = pkgInfo.optString("logisticsStatusDesc").trim()
                    fallbackStation = extractStationFromDesc(pkgInfo.optString("lastLogisticDetail"))
                }
            }
        }

        // 2. Register the waybill in Taobao Cainiao miniapp's query list.
        if (cpCode.isNotEmpty()) {
            runCatching {
                val packItem = JSONObject()
                    .put("mailNo", cleanMail)
                    .put("cpCode", cpCode)
                val addBody = JSONObject()
                    .put("packList", JSONArray().put(packItem).toString())
                    .put("appName", "TAOBAOMINIAPP")
                client.call(API_ADD_BATCH, "1.0", addBody)
            }
        }

        // 3. Unlock masked pickup codes on non-Taobao / privacy-number parcels via full-waybill verification.
        if (cpCode.isNotEmpty()) {
            runCatching {
                val verifyBody = JSONObject()
                    .put("mailNo", cleanMail)
                    .put("cpCode", cpCode)
                    .put("inputMailNo", cleanMail)
                    .put("accountType", 2)
                val vr = client.call(API_VERIFY_MAILNO, "1.0", verifyBody)
                Log.d(TAG, "cainiao verify mail=$cleanMail cp=$cpCode ret=${vr.retCode}")
            }
        }

        // 4. Fetch the full package entry by mailNo (with TAOBAOMINIAPP + needStationInfo=true).
        val now = System.currentTimeMillis()
        var found: Parcel? = null
        var rawPostName = ""
        runCatching {
            val queryBody = JSONObject()
                .put("mailNo", cleanMail)
                .put("appName", "TAOBAOMINIAPP")
                .put("needStationInfo", true)
                .put("needRecommendPackageView", true)
                .put("needRecommendPackageInfo", true)
                .put("needAuthControl", true)
                .put("needWaybillItemInfo", true)
                .put("currentPage", 1)
                .put("pageSize", 5)
            if (cpCode.isNotEmpty()) queryBody.put("cpCode", cpCode)
            val qr = client.call(API_BY_MAILNO, "1.0", queryBody)
            if (qr.ok) {
                val arr = qr.json?.optJSONObject("data")?.optJSONArray("result")
                if (arr != null && arr.length() > 0) {
                    rawPostName = extractPostName(arr.optJSONObject(0))
                    val parsed = ParcelParser.parsePackageList(arr, auth.uid, auth.label, now)
                    found = parsed.firstOrNull { it.trackingNo.equals(cleanMail, true) } ?: parsed.firstOrNull()
                }
            }
        }

        // 5. Fallback: Taobao Cainiao miniapp lightapp package list (always includes verified parcels).
        if (found == null || found!!.pickupCode.isEmpty()) {
            runCatching {
                val lightBody = JSONObject()
                    .put("appName", "TAOBAOMINIAPP")
                    .put("pageSize", 20)
                    .put("currentPage", 1)
                    .put("needTemporality", false)
                    .put("needStationInfo", true)
                    .put("needRecommendPackageInfo", true)
                    .put("needAuthControl", true)
                val rl = client.call(API_LIST_LIGHTAPP, API_LIST_VERSION, lightBody)
                if (rl.ok) {
                    val arr = rl.json?.optJSONObject("data")?.optJSONArray("result")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            if (obj.optString("mailNo").equals(cleanMail, true)) {
                                if (rawPostName.isEmpty()) rawPostName = extractPostName(obj)
                                val lightMatch = ParcelParser.parsePackageList(
                                    JSONArray().put(obj), auth.uid, auth.label, now,
                                ).firstOrNull()
                                if (lightMatch != null) {
                                    found = mergeLookup(found, lightMatch)
                                }
                                break
                            }
                        }
                    }
                }
            }
        }

        // 6. Fallback: PDS list with needTemporality=true (some stations attach packageStation here).
        if (found == null || found!!.pickupCode.isEmpty()) {
            runCatching {
                val info = JSONObject()
                    .put("needFindTemporality", true)
                    .put("needAppointment", true)
                val body = JSONObject()
                    .put("pageSize", 40)
                    .put("currentPage", 1)
                    .put("needTemporality", true)
                    .put("needDynInfo", info.toString().replace('"', '\''))
                val rp = client.call(API_LIST_PDS, API_LIST_VERSION, body)
                if (rp.ok) {
                    val list = rp.json?.optJSONObject("data")?.optJSONArray("packages")
                    if (list != null) {
                        for (i in 0 until list.length()) {
                            val obj = list.optJSONObject(i) ?: continue
                            if (obj.optString("mailNo").equals(cleanMail, true)) {
                                if (rawPostName.isEmpty()) rawPostName = extractPostName(obj)
                                val pdsMatch = ParcelParser.parsePackageList(
                                    JSONArray().put(obj), auth.uid, auth.label, now,
                                ).firstOrNull()
                                if (pdsMatch != null) {
                                    found = mergeLookup(found, pdsMatch)
                                }
                                break
                            }
                        }
                    }
                }
            }
        }

        val bestStation = listOf(found?.stationName.orEmpty(), rawPostName, fallbackStation)
            .firstOrNull { it.isNotBlank() && it != "菜鸟驿站" }
            ?: listOf(found?.stationName.orEmpty(), rawPostName, fallbackStation).firstOrNull { it.isNotBlank() }.orEmpty()

        val resultParcel = found?.let {
            it.copy(
                stationName = bestStation.ifEmpty { it.stationName },
                carrier = it.carrier.ifEmpty { fallbackCarrier },
                status = it.status.ifEmpty { fallbackStatus },
            )
        } ?: if (bestStation.isNotEmpty() || fallbackStatus.isNotEmpty()) {
            Parcel(
                key = "cnlookup:$cleanMail",
                app = Apps.CAINIAO,
                accountUid = auth.uid,
                accountLabel = auth.label,
                pickupCode = "",
                barcode = cleanMail,
                codeType = "mailno",
                stationName = bestStation,
                carrier = fallbackCarrier,
                trackingNo = cleanMail,
                status = fallbackStatus,
                updatedAt = now,
            )
        } else null

        return WaybillLookup(ok = resultParcel != null || cpCode.isNotEmpty(), cpCode = cpCode, parcel = resultParcel)
    }

    /**
     * Queries a waybill through the hooked Cainiao App's own MTOP SDK (`CainiaoMtopBridge`).
     * Uses the live Cainiao App login session directly (so it works even when the Cainiao App
     * is signed into a different Taobao account than ParcelDock's built-in web login).
     * Aborts immediately if the first call times out (Cainiao App not alive / not hooked).
     */
    private fun lookupViaBroker(
        ctx: Context,
        mailNo: String,
        cpCodeHint: String,
        stationId: String,
        now: Long,
    ): WaybillLookup? {
        var cpCode = cpCodeHint.trim().uppercase()
        var best: Parcel? = null

        // Probe broker liveness & resolve cpCode via search (or station package when stationId known).
        if (stationId.isNotEmpty()) {
            val stReply = CainiaoMtopBridge.fetchStationPackage(
                ctx = ctx,
                stationId = stationId,
                stationType = "1",
                mailNo = mailNo,
                timeoutMs = 2_000L,
            ) ?: return null
            if (stReply.ok && stReply.data != null) {
                val parsed = ParcelParser.parse(stReply.data, "", "", now)
                    .firstOrNull { it.pickupCode.isNotEmpty() || it.stationName.isNotEmpty() }
                if (parsed != null) best = mergeLookup(best, parsed)
                if (best?.pickupCode?.isNotEmpty() == true) {
                    return WaybillLookup(ok = true, cpCode = cpCode, parcel = best)
                }
            }
        }

        if (cpCode.isEmpty()) {
            val sr = CainiaoMtopBridge.request(
                ctx = ctx,
                api = "$API_SEARCH.cn",
                data = JSONObject().put("mailNo", mailNo),
                timeoutMs = 2_000L,
            ) ?: return null
            if (sr.ok) {
                val pkgInfo = sr.data?.optJSONObject("data")?.optJSONObject("packageInfo")
                    ?: sr.data?.optJSONObject("packageInfo")
                val detected = pkgInfo?.optString("partnerCode").orEmpty().trim()
                if (detected.isNotEmpty()) cpCode = detected.uppercase()
            }
        }

        // Register waybill in Cainiao App's query list so query.packageListByMailNo.cn resolves it.
        if (cpCode.isNotEmpty()) {
            val addBody = JSONObject()
                .put("packList", JSONArray().put(JSONObject().put("mailNo", mailNo).put("cpCode", cpCode)).toString())
                .put("appName", "GUOGUO")
            val addReply = CainiaoMtopBridge.request(
                ctx = ctx,
                api = "$API_ADD_BATCH.cn",
                data = addBody,
                timeoutMs = 2_000L,
            ) ?: return if (best != null) WaybillLookup(true, cpCode, best) else null
            if (!addReply.ok) {
                Log.d(TAG, "broker add.batch ret=${addReply.ret}")
            }
        }

        // Query packageListByMailNo.cn inside Cainiao App.
        val queryBody = JSONObject()
            .put("mailNo", mailNo)
            .put("appName", "GUOGUO")
            .put("needRecommendPackageView", true)
            .put("needRecommendPackageInfo", true)
            .put("needAuthControl", true)
            .put("needWaybillItemInfo", true)
            .put("currentPage", 1)
            .put("pageSize", 5)
        if (cpCode.isNotEmpty()) queryBody.put("cpCode", cpCode)
        val qr = CainiaoMtopBridge.request(
            ctx = ctx,
            api = "$API_BY_MAILNO.cn",
            data = queryBody,
            timeoutMs = 2_500L,
        )
        if (qr?.ok == true && qr.data != null) {
            val arr = qr.data.optJSONArray("result")
            if (arr != null && arr.length() > 0) {
                val postName = extractPostName(arr.optJSONObject(0))
                val parsed = ParcelParser.parsePackageList(arr, "", "", now)
                    .firstOrNull { it.trackingNo.equals(mailNo, true) }
                    ?: ParcelParser.parsePackageList(arr, "", "", now).firstOrNull()
                if (parsed != null) {
                    val withStation = if (isMoreSpecificStation(postName, parsed.stationName)) {
                        parsed.copy(stationName = postName)
                    } else parsed
                    best = mergeLookup(best, withStation)
                }
            }
        }

        // Fallback: native detail endpoint (.cn) used when opening a searched waybill in Cainiao App.
        if (best == null || best!!.pickupCode.isEmpty()) {
            val detBody = JSONObject().put("mailNo", mailNo)
            if (cpCode.isNotEmpty()) detBody.put("resCode", cpCode)
            val dr = CainiaoMtopBridge.request(
                ctx = ctx,
                api = "mtop.cainiao.lde.detail.orderCode.mailNo.resCode.get.cn",
                data = detBody,
                timeoutMs = 2_500L,
            )
            if (dr?.ok == true && dr.data != null) {
                val parsed = ParcelParser.parse(dr.data, "", "", now)
                    .firstOrNull { it.pickupCode.isNotEmpty() }
                if (parsed != null) best = mergeLookup(best, parsed)
            }
        }

        return if (best != null || cpCode.isNotEmpty()) {
            WaybillLookup(ok = best != null, cpCode = cpCode, parcel = best)
        } else null
    }

    /**
     * Automatically looks up waiting-for-pickup PDD parcels that have a tracking number but no
     * pickup code via saved Cainiao credentials (and Cainiao App broker when available), writing
     * any discovered pickup code or refined station name back onto the PDD parcel row.
     */
    fun enrichPddWaitingParcels(ctx: Context, force: Boolean = false): Int {
        val db = PickupDb.get(ctx)
        val candidates = db.parcels(null).filter { isPddWaitingWithoutCode(it) }
        if (candidates.isEmpty()) return 0
        var updatedCount = 0
        for (p in candidates) {
            val res = enrichSingleParcel(ctx, p, force = force)
            if (res.updated) updatedCount++
        }
        if (updatedCount > 0) {
            IngestHandler.notifyDataChanged(ctx)
        }
        return updatedCount
    }

    /** Looks up one parcel's tracking number in Cainiao and merges any new code/station info. */
    fun enrichSingleParcel(ctx: Context, parcel: Parcel, force: Boolean = true): EnrichResult {
        val track = ParcelFields.tracking(parcel.trackingNo)
        if (track.isEmpty()) return EnrichResult(false, note = "暂无运单号")
        val now = System.currentTimeMillis()
        if (!force) {
            val prev = lastEnrichAt[track] ?: 0L
            if (now - prev < ENRICH_THROTTLE_MS) return EnrichResult(false, note = "throttled")
        }
        lastEnrichAt[track] = now

        val db = PickupDb.get(ctx)
        val cpHint = guessCpCode(parcel.carrier, track)
        var bestCp = cpHint
        var foundCode = ""
        var foundStation = ""
        var foundAddress = ""
        var foundShelf = ""
        var foundCarrier = ""

        // 0. Local cross-account / cross-app reuse: if another synced account or Cainiao Hook
        //    already captured a pickup code for this exact tracking number, merge it immediately.
        val localPeers = db.parcels(null).filter {
            it.trackingNo.equals(track, ignoreCase = true) &&
                !(it.app == parcel.app && it.accountUid == parcel.accountUid)
        }
        for (peer in localPeers) {
            if (foundCode.isEmpty() && peer.pickupCode.isNotBlank()) foundCode = peer.pickupCode
            if (isMoreSpecificStation(peer.stationName, foundStation)) foundStation = peer.stationName
            if (foundAddress.isEmpty() && peer.stationAddress.isNotBlank()) foundAddress = peer.stationAddress
            if (foundShelf.isEmpty() && peer.shelf.isNotBlank()) foundShelf = peer.shelf
            if (foundCarrier.isEmpty() && peer.carrier.isNotBlank()) foundCarrier = peer.carrier
        }

        // 1. Try Cainiao App in-process MTOP broker only if Cainiao App is installed.
        val hasCainiaoApp = runCatching {
            ctx.packageManager.getLaunchIntentForPackage(Apps.PKG_CAINIAO) != null
        }.getOrDefault(false)
        if (foundCode.isEmpty() && hasCainiaoApp) {
            val brokerLookup = runCatching { lookupViaBroker(ctx, track, bestCp, extractCainiaoStationId(parcel), now) }.getOrNull()
            if (brokerLookup != null) {
                if (brokerLookup.cpCode.isNotEmpty()) bestCp = brokerLookup.cpCode
                brokerLookup.parcel?.let { lp ->
                    if (foundCode.isEmpty() && lp.pickupCode.isNotEmpty()) foundCode = lp.pickupCode
                    if (isMoreSpecificStation(lp.stationName, foundStation)) foundStation = lp.stationName
                    if (foundAddress.isEmpty() && lp.stationAddress.isNotEmpty()) foundAddress = lp.stationAddress
                    if (foundShelf.isEmpty() && lp.shelf.isNotEmpty()) foundShelf = lp.shelf
                    if (foundCarrier.isEmpty() && lp.carrier.isNotEmpty()) foundCarrier = lp.carrier
                }
            }
        }

        // 2. Try Cainiao H5 MTOP lookup with saved Taobao/Cainiao credentials.
        val cnCreds = db.credentials(Apps.CAINIAO)
        if (foundCode.isEmpty()) {
            for (row in cnCreds) {
                val cookies = CainiaoCredential.parse(row.token)
                if (cookies.isEmpty()) continue
                val base = TaobaoAuth.from(cookies)
                if (!base.hasLogin) continue
                val auth = base.copy(label = base.label.ifEmpty { row.label })
                val lookup = runCatching { lookupByMailNo(auth, track, bestCp) }.getOrNull() ?: continue
                if (lookup.cpCode.isNotEmpty()) bestCp = lookup.cpCode
                val lp = lookup.parcel ?: continue
                if (foundCode.isEmpty() && lp.pickupCode.isNotEmpty()) foundCode = lp.pickupCode
                if (isMoreSpecificStation(lp.stationName, foundStation)) foundStation = lp.stationName
                if (foundAddress.isEmpty() && lp.stationAddress.isNotEmpty()) foundAddress = lp.stationAddress
                if (foundShelf.isEmpty() && lp.shelf.isNotEmpty()) foundShelf = lp.shelf
                if (foundCarrier.isEmpty() && lp.carrier.isNotEmpty()) foundCarrier = lp.carrier
                if (foundCode.isNotEmpty()) break
            }
        }

        val refinedStation = if (isMoreSpecificStation(foundStation, parcel.stationName)) foundStation else parcel.stationName
        val nextCode = foundCode.ifEmpty { parcel.pickupCode }
        val nextAddress = parcel.stationAddress.ifEmpty { foundAddress }
        val nextShelf = parcel.shelf.ifEmpty { foundShelf }
        val nextCarrier = parcel.carrier.ifEmpty { foundCarrier }
        val changed = nextCode != parcel.pickupCode ||
            refinedStation != parcel.stationName ||
            nextAddress != parcel.stationAddress ||
            nextShelf != parcel.shelf ||
            nextCarrier != parcel.carrier

        if (changed) {
            val merged = parcel.copy(
                pickupCode = nextCode,
                codeType = if (nextCode.isNotEmpty()) "pickup" else parcel.codeType,
                stationName = refinedStation,
                stationAddress = nextAddress,
                shelf = nextShelf,
                carrier = nextCarrier,
                updatedAt = maxOf(parcel.updatedAt, now),
            )
            db.upsertParcels(listOf(merged))
            Log.i(TAG, "cainiao enrich ok mail=$track code=${nextCode.isNotEmpty()} station=$refinedStation")
        }

        // Ensure parcels that originated in PDD/JD/Douyin stay only under their original platform
        // even if Cainiao's query history previously synced a duplicate row under the Taobao account.
        val purged = purgeNonCainiaoDuplicates(db, track)
        if (changed || purged > 0) {
            IngestHandler.notifyDataChanged(ctx)
        }

        return EnrichResult(
            updated = changed,
            pickupCode = nextCode,
            stationName = refinedStation,
            cpCode = bestCp,
            note = when {
                nextCode.isNotEmpty() -> "已从菜鸟获取取件码"
                cnCreds.isEmpty() -> "未登录菜鸟账号"
                else -> "菜鸟暂未返回取件码"
            },
        )
    }

    internal fun isTaobaoNativeOrder(p: Parcel): Boolean {
        val raw = p.raw
        if (raw.isBlank()) return false
        return raw.contains("\"isTao\":\"1\"") ||
            raw.contains("\"isTao\":1") ||
            raw.contains("\"pkgSource\":\"TAOBAO\"") ||
            raw.contains("\"pkgSource\":\"TMALL\"")
    }

    /**
     * Filters out Cainiao-synced query records (`GUOGUO_QUERY` / non-Taobao orders) whose
     * tracking numbers already belong to another platform (PDD/JD/Douyin), merging any newly
     * discovered pickup code or station details back onto the original platform's parcel and
     * purging any pre-existing duplicate row under Cainiao.
     */
    fun filterAndMergeNonCainiaoParcels(db: PickupDb, cnParcels: List<Parcel>): List<Parcel> {
        val existing = db.parcels(null)
        val externalByTracking = existing
            .filter { it.app != Apps.CAINIAO && it.app != Apps.SCREEN && it.trackingNo.isNotBlank() }
            .groupBy { ParcelFields.tracking(it.trackingNo).uppercase() }
        if (externalByTracking.isEmpty()) return cnParcels

        val kept = ArrayList<Parcel>(cnParcels.size)
        val backfills = ArrayList<Parcel>()
        for (cn in cnParcels) {
            val tn = ParcelFields.tracking(cn.trackingNo).uppercase()
            val targets = if (tn.isNotEmpty()) externalByTracking[tn] else null
            if (targets != null && !isTaobaoNativeOrder(cn)) {
                for (orig in targets) {
                    val merged = mergeExternalWithCainiao(orig, cn)
                    if (merged != null) backfills.add(merged)
                }
            } else {
                kept.add(cn)
            }
        }
        if (backfills.isNotEmpty()) {
            db.upsertParcels(backfills)
        }
        purgeNonCainiaoDuplicates(db)
        return kept
    }

    /** Removes pre-existing non-Taobao duplicate rows under Cainiao when another platform owns that trackingNo. */
    fun purgeNonCainiaoDuplicates(db: PickupDb, onlyTracking: String = ""): Int {
        val targetTn = ParcelFields.tracking(onlyTracking).uppercase()
        val all = db.parcels(null)
        val externalByTracking = all
            .filter { it.app != Apps.CAINIAO && it.app != Apps.SCREEN && it.trackingNo.isNotBlank() }
            .groupBy { ParcelFields.tracking(it.trackingNo).uppercase() }
        if (externalByTracking.isEmpty()) return 0

        var removed = 0
        val backfills = ArrayList<Parcel>()
        for (row in all) {
            if (row.app != Apps.CAINIAO || row.trackingNo.isBlank()) continue
            val tn = ParcelFields.tracking(row.trackingNo).uppercase()
            if (targetTn.isNotEmpty() && tn != targetTn) continue
            val owners = externalByTracking[tn] ?: continue
            if (isTaobaoNativeOrder(row)) continue
            for (orig in owners) {
                val merged = mergeExternalWithCainiao(orig, row)
                if (merged != null) backfills.add(merged)
            }
            removed += db.removeParcelRow(row.key)
        }
        if (backfills.isNotEmpty()) {
            db.upsertParcels(backfills)
        }
        return removed
    }

    private fun mergeExternalWithCainiao(orig: Parcel, cn: Parcel): Parcel? {
        val nextCode = orig.pickupCode.ifEmpty { cn.pickupCode }
        val nextStation = if (isMoreSpecificStation(cn.stationName, orig.stationName)) cn.stationName else orig.stationName
        val nextAddress = orig.stationAddress.ifEmpty { cn.stationAddress }
        val nextShelf = orig.shelf.ifEmpty { cn.shelf }
        val nextCarrier = orig.carrier.ifEmpty { cn.carrier }
        val changed = nextCode != orig.pickupCode ||
            nextStation != orig.stationName ||
            nextAddress != orig.stationAddress ||
            nextShelf != orig.shelf ||
            nextCarrier != orig.carrier
        if (!changed) return null
        return orig.copy(
            pickupCode = nextCode,
            codeType = if (nextCode.isNotEmpty()) "pickup" else orig.codeType,
            stationName = nextStation,
            stationAddress = nextAddress,
            shelf = nextShelf,
            carrier = nextCarrier,
            updatedAt = maxOf(orig.updatedAt, cn.updatedAt),
        )
    }

    internal fun isPddWaitingWithoutCode(p: Parcel): Boolean {
        if (p.app != Apps.PDD) return false
        if (p.pickupCode.isNotBlank() || p.trackingNo.isBlank()) return false
        if (ParcelFields.collected(p.status)) return false
        return ParcelFields.awaitingPickup(p.status) ||
            p.status.contains("到站") ||
            p.status.contains("驿站") ||
            p.raw.contains("\"IN_CABINET\"") ||
            p.raw.contains("\"statusTag\":\"待取件\"")
    }

    internal fun extractCainiaoStationId(p: Parcel): String {
        val raw = p.raw
        if (raw.isBlank()) return ""
        val isCnStation = raw.contains("CNSTATION", ignoreCase = true) ||
            p.stationName.contains("菜鸟") ||
            raw.contains("菜鸟驿站")
        if (!isCnStation) return ""
        return snRegex.find(raw)?.groupValues?.getOrNull(1).orEmpty()
    }

    internal fun guessCpCode(carrier: String, trackingNo: String): String {
        val c = carrier.trim().uppercase()
        val tn = trackingNo.trim().uppercase()
        return when {
            c.contains("POSTB") || c.contains("邮政") -> if (c.contains("EMS")) "EMS" else "POSTB"
            c.contains("EMS") -> "EMS"
            c.contains("ZTO") || c.contains("中通") -> "ZTO"
            c.contains("YTO") || c.contains("圆通") || tn.startsWith("YT") -> "YTO"
            c.contains("STO") || c.contains("申通") -> "STO"
            c.contains("YUNDA") || c.contains("韵达") -> "YUNDA"
            c.contains("SF") || c.contains("顺丰") || tn.startsWith("SF") -> "SF"
            c.contains("JT") || c.contains("极兔") || tn.startsWith("JT") -> "JT"
            c.contains("JD") || c.contains("京东") || tn.startsWith("JD") -> "JD"
            c.contains("DBL") || c.contains("德邦") -> "DBL"
            c.contains("HTKY") || c.contains("百世") -> "HTKY"
            else -> ""
        }
    }

    private fun isMoreSpecificStation(candidate: String, current: String): Boolean {
        val cand = candidate.trim()
        if (cand.isEmpty()) return false
        val cur = current.trim()
        if (cur.isEmpty()) return true
        val generic = setOf("菜鸟驿站", "驿站", "自提点", "快递柜", "代收点")
        return cur in generic && cand !in generic && cand.length > cur.length
    }

    private fun extractPostName(obj: JSONObject?): String {
        if (obj == null) return ""
        val f2 = obj.optString("feature2").trim()
        if (f2.startsWith("{")) {
            val postName = runCatching { JSONObject(f2).optString("postName").trim() }.getOrDefault("")
            if (postName.isNotEmpty()) return postName
        }
        return extractStationFromDesc(obj.optString("lastLogisticDetail"))
    }

    private fun extractStationFromDesc(desc: String): String {
        if (desc.isBlank()) return ""
        val m = Regex("由([^。，,！!【】]{2,30}(?:菜鸟驿站|驿站|快递柜|自提点|代收点))代收").find(desc)
        return m?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }

    private fun mergeLookup(a: Parcel?, b: Parcel): Parcel {
        if (a == null) return b
        return a.copy(
            pickupCode = a.pickupCode.ifEmpty { b.pickupCode },
            stationName = if (isMoreSpecificStation(b.stationName, a.stationName)) b.stationName else a.stationName,
            stationAddress = a.stationAddress.ifEmpty { b.stationAddress },
            shelf = a.shelf.ifEmpty { b.shelf },
            carrier = a.carrier.ifEmpty { b.carrier },
            status = a.status.ifEmpty { b.status },
        )
    }

    /**
     * Queries Cainiao's H5 waybill search & logistics detail endpoints for one active tracking number.
     * Covers cross-platform parcels (e.g. PDD/Douyin/JD) delivered to a Cainiao Station even when
     * `queryPdsPackageDataList` omits them (`inPackageList=false`), and detects real-time station
     * arrival (`AGENT_SIGN` -> 待取件) or sign-off (`SIGN` -> 已签收).
     */
    fun enrichTracking(
        auth: TaobaoAuth,
        trackingNo: String,
        sharedClient: MtopClient? = null,
        recentByAccount: MutableMap<String, List<Parcel>>? = null,
        onResponse: ((MtopResult) -> Unit)? = null,
    ): Parcel? {
        val tn = ParcelFields.tracking(trackingNo)
        if (tn.isEmpty() || !auth.hasLogin) return null
        val client = sharedClient ?: MtopClient(auth.cookieHeader)
        val now = System.currentTimeMillis()
        val pieces = ArrayList<Parcel>(3)
        var packageId = ""
        runCatching {
            val sRes = client.call(API_MINIAPP_SEARCH, "1.0", JSONObject().put("mailNo", tn))
            onResponse?.invoke(sRes)
            if (rejectsSession(sRes.retCode)) return null
            if (sRes.ok) {
                ParcelParser.parseMiniappSearch(sRes.json, tn, auth.uid, auth.label, now)?.let {
                    pieces.add(it)
                    packageId = ParcelParser.matchedPackageId(sRes.json, tn)
                }
            }
        }
        runCatching {
            val dRes = client.call(
                API_LOGISTICS_DETAIL,
                "1.0",
                JSONObject().put("mailNo", tn).put("appName", "GUOGUO"),
            )
            onResponse?.invoke(dRes)
            if (rejectsSession(dRes.retCode)) return ParcelParser.combineLookup(pieces, tn)
            if (dRes.ok) {
                ParcelParser.parseDetailMailNo(dRes.json, tn, auth.uid, auth.label, now)?.let { pieces.add(it) }
            }
        }
        val current = ParcelParser.combineLookup(pieces, tn)
        if (current == null && pieces.isNotEmpty()) return null
        if (current != null && current.pickupCode.isBlank() && ParcelFields.awaitingPickup(current.status) &&
            packageId.isNotEmpty()) {
            // Only the ID returned by this account for this exact waybill may be used.
            runCatching {
                val page = listVariants().first().put("packageIdList", org.json.JSONArray().put(packageId).toString())
                val card = client.call(API_LIST, API_LIST_VERSION, page)
                onResponse?.invoke(card)
                if (rejectsSession(card.retCode)) return current
                if (card.ok) {
                    val fields = ParcelParser.parse(card.json, auth.uid, auth.label, now)
                    pieces.addAll(fields.filter { ParcelFields.tracking(it.trackingNo) == tn })
                }
            }
        }
        // Search and the account list may be updated at different times. After returning from
        // Taobao check the same account's recent cards once, without importing unrelated rows.
        val matched = ParcelParser.combineLookup(pieces, tn)
        if (recentByAccount == null || (matched == null && pieces.isNotEmpty()) ||
            matched != null && (matched.pickupCode.isNotBlank() || ParcelFields.collected(matched.status))) return matched
        val recent = recentByAccount.getOrPut(auth.uid) {
            runCatching {
                val reply = client.call(API_LIST_PDS, API_LIST_VERSION, accountPage(1))
                onResponse?.invoke(reply)
                val cards = if (reply.ok) reply.json?.optJSONObject("data")?.optJSONArray("packages") else null
                ParcelParser.parseCards(cards, auth.uid, auth.label, now)
            }.getOrDefault(emptyList())
        }
        return ParcelParser.combineLookup(pieces + recent, tn)
    }
}
