package com.crola.pickup.standalone.cainiao

import android.content.Context
import com.crola.pickup.model.Apps
import com.crola.pickup.model.CainiaoStationCode
import com.crola.pickup.model.ModuleConfig
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.PickupDb
import org.json.JSONObject

/** Only display the unmodified identity code returned for the station, with a bounded lifetime. */
object CainiaoOutbound {
    private const val API_MINI_APP_ID = "mtop.cainiao.nbpickup.identity.code.mini.app"
    private const val API_STATION = "mtop.cainiao.nbpickup.identitycode.get"
    private const val API_XNST_IDENTITY = "mtop.cainiao.pickup.identity.getIdentityMessage"
    private const val UNAVAILABLE = "未获取到在线码，请在菜鸟首页亮码"

    /** Config keys holding the offline TOTP seed JSON and the account that seed belongs to. */
    const val CONFIG_TOTP_SEED = "cainiao_totp_seed"
    const val CONFIG_TOTP_SEED_UID = "cainiao_totp_seed_uid"

    data class Result(
        val ok: Boolean,
        val code: String = "",
        val expireAtMs: Long = 0L,
        val source: String = "",
        val error: String = "",
    )

    @Synchronized
    fun fetchIdentityCode(
        ctx: Context,
        preferredUid: String? = null,
        allowBrokerFallback: Boolean = true,
        brokerTimeoutMs: Long = 3_500L,
        forceRefresh: Boolean = false,
    ): Result {
        val db = PickupDb.get(ctx)
        val uid = preferredUid?.removePrefix("cn:").orEmpty()
        val now = System.currentTimeMillis()
        val cfg = db.config()
        val creds = db.credentials(Apps.CAINIAO)
        val selected = creds.firstOrNull { uid.isEmpty() || it.uid == uid }

        // Campus Cainiao Station mode (user-enabled switch): fetch `XNST...` identity barcode
        // directly from `mtop.cainiao.pickup.identity.getIdentityMessage` (3-min TTL).
        if (cfg.cainiaoStationXnst) {
            if (!forceRefresh &&
                cfg.cainiaoIdentitySource == CainiaoStationCode.SOURCE_H5_XNST &&
                CainiaoStationCode.accepts(cfg.cainiaoIdentityCode, CainiaoStationCode.SOURCE_H5_XNST) &&
                cfg.cainiaoIdentityExpireAt > now + 60_000L &&
                (uid.isEmpty() || cfg.cainiaoIdentityUid == uid) &&
                cfg.cainiaoIdentityUid.isNotBlank()
            ) {
                return Result(true, cfg.cainiaoIdentityCode, cfg.cainiaoIdentityExpireAt, CainiaoStationCode.SOURCE_H5_XNST)
            }
            if (selected == null) {
                return Result(false, error = "请先在模块内登录淘宝账号以获取菜鸟驿站身份码")
            }
            val auth = TaobaoAuth.from(CainiaoCredential.parse(selected.token))
            if (!auth.hasLogin || auth.uid != selected.uid) {
                return Result(false, error = "淘宝登录态无效，请重新登录")
            }
            val xnstRes = fetchViaXnstH5(auth)
            return if (xnstRes.ok) persist(ctx, db, xnstRes, selected.uid) else xnstRes
        }

        val cachedApp = CainiaoStationCode.appCaptured(cfg, uid.ifEmpty { null }, now)

        if (!forceRefresh) {
            // Automatic tick:
            // 1) Keep fresh CS80 captured live from Cainiao App (`hook_passive`) until it expires.
            cachedApp?.let { return Result(true, it.code, it.until, it.source) }
            // 2) Verified offline TOTP seed (`codeTypeVerified == true` -> CS80...): zero-latency,
            //    auto-rotates every 10 minutes with NO Cainiao App background process needed.
            generateOffline(ctx, db, cfg, uid.ifEmpty { null }, now)?.let { if (it.ok) return it }
        }

        // Manual refresh (`forceRefresh == true`) OR no cached CS80 yet:
        // Try native Cainiao App broker (`mtop.cainiao.nbpickup.identitycode.get.cn` -> fresh online
        // CS80...) first when Cainiao App is alive in background, and ensure verified offline seed
        // is cached for the next 14 days.
        if (allowBrokerFallback && uid.isEmpty() && creds.size <= 1) {
            val prevCode = cfg.cainiaoIdentityCode
            val reply = CainiaoMtopBridge.fetchIdentityCodeViaBroker(
                ctx,
                timeoutMs = if (forceRefresh) minOf(brokerTimeoutMs, 1_800L) else brokerTimeoutMs,
            )
            if (reply?.ok == true) {
                val existingSeed = CainiaoTotpGenerator.OfflineSeed.fromJson(db.getConfig(CONFIG_TOTP_SEED))
                if (existingSeed == null || !existingSeed.isStationUsable()) {
                    runCatching { CainiaoMtopBridge.tryCacheOfflineSeedViaBroker(ctx, timeoutMs = 2_000L) }
                }
                val afterApp = CainiaoStationCode.appCaptured(db.config(), null, System.currentTimeMillis())
                if (afterApp != null && (!forceRefresh || afterApp.code != prevCode)) {
                    return Result(true, afterApp.code, afterApp.until, afterApp.source)
                }
                val result = parseModel(reply.data?.optJSONObject("model"), "broker")
                if (result.ok) return persist(ctx, db, result, "")
                if (afterApp != null) return Result(true, afterApp.code, afterApp.until, afterApp.source)
            }
        }

        // When Cainiao App is NOT running in background during a manual refresh, immediately switch
        // to the verified offline TOTP generator (`local_totp` -> valid CS80..., no Cainiao process
        // needed!) rather than getting stuck on an old `hook_passive` code or falling back to CS10.
        if (forceRefresh) {
            generateOffline(ctx, db, cfg, uid.ifEmpty { null }, now)?.let { if (it.ok) return it }
        }

        // Last-resort Taobao H5 fallback (`h5_station` CS80 first, then `h5_guoguo` CS10) when
        // Cainiao App is not running and no verified offline TOTP seed has been captured yet.
        var failure = Result(false, error = "请登录淘宝或在菜鸟首页亮码")
        if (selected != null) {
            val auth = TaobaoAuth.from(CainiaoCredential.parse(selected.token))
            if (auth.hasLogin && auth.uid == selected.uid) {
                failure = fetchViaH5(auth)
                if (failure.ok) return persist(ctx, db, failure, selected.uid)
            }
        }
        // If manual refresh failed everywhere but a valid hook capture still exists, keep it.
        if (forceRefresh && cachedApp != null) {
            return Result(true, cachedApp.code, cachedApp.until, cachedApp.source)
        }
        return failure
    }

    /**
     * Mints the current TOTP window's code from the cached seed. Returns null when there is no
     * seed, the seed is expired, or it belongs to another account; the caller then falls through
     * to the hook capture / H5 / broker path unchanged.
     */
    private fun generateOffline(
        ctx: Context,
        db: PickupDb,
        cfg: ModuleConfig,
        account: String?,
        now: Long,
    ): Result? {
        val seed = CainiaoTotpGenerator.OfflineSeed.fromJson(cfg.cainiaoTotpSeed) ?: return null
        val bound = cfg.cainiaoTotpSeedUid.trim()
        // An unattributed seed is never served; a seed bound elsewhere is not this account's.
        if (bound.isEmpty()) return null
        if (account != null && bound != account) return null
        // Never serve legacy/unverified seeds whose codeType slot (A..F) was guessed instead of
        // paired with Cainiao's request / IdentityBean — guessing fails 5 out of 6 times at stations.
        if (!seed.isStationUsable(now)) return null
        val gen = CainiaoTotpGenerator.generate(seed, now) ?: return null
        val source = CainiaoStationCode.SOURCE_LOCAL_TOTP
        if (!CainiaoStationCode.accepts(gen.code, source)) return null
        if (gen.windowExpireAtMs <= now) return null
        // Same window, same code, already stored: skip the write so the 15 s refresh tick does
        // not touch SQLite for nothing.
        if (cfg.cainiaoIdentityCode == gen.code && cfg.cainiaoIdentitySource == source &&
            cfg.cainiaoIdentityExpireAt == gen.windowExpireAtMs && cfg.cainiaoIdentityUid == bound
        ) return Result(true, gen.code, gen.windowExpireAtMs, source)
        return persist(ctx, db, Result(true, gen.code, gen.windowExpireAtMs, source), bound)
    }

    private fun persist(ctx: Context, db: PickupDb, result: Result, uid: String): Result {
        if (!db.saveCainiaoCode(result.code, result.expireAtMs, result.source, uid)) {
            return Result(false, error = "出库码未替换，请查看当前来源或重试")
        }
        IngestHandler.notifyDataChanged(ctx)
        return result
    }

    internal fun parseModel(model: JSONObject?, source: String, now: Long = System.currentTimeMillis()): Result {
        if (model == null) return Result(false, error = UNAVAILABLE)
        if (!model.optBoolean("mobileExists", true)) {
            return Result(false, error = "请先在菜鸟绑定取件手机号")
        }
        val code = model.optString("identityCode", "").trim()
        if (!CainiaoStationCode.accepts(code, source)) return Result(false, error = UNAVAILABLE)
        val until = CainiaoStationCode.expiration(model.opt("expireTime"), now)
        if (until <= now) return Result(false, error = "出库码过期或有效期不明，请在菜鸟首页亮码")
        return Result(true, code, until, source)
    }

    internal fun parseXnstData(data: JSONObject?, now: Long = System.currentTimeMillis()): Result {
        val inner = data?.optJSONObject("data") ?: data
            ?: return Result(false, error = "未获取到菜鸟驿站身份码")
        val code = inner.optString("identityCode", "").trim()
        if (!CainiaoStationCode.accepts(code, CainiaoStationCode.SOURCE_H5_XNST)) {
            return Result(false, error = "未返回有效的 XNST 菜鸟驿站身份码")
        }
        return Result(
            ok = true,
            code = code,
            expireAtMs = now + CainiaoStationCode.XNST_WINDOW_MS,
            source = CainiaoStationCode.SOURCE_H5_XNST,
        )
    }

    private fun fetchViaXnstH5(auth: TaobaoAuth): Result {
        val client = MtopClient(auth.cookieHeader)
        val res = try {
            client.call(API_XNST_IDENTITY, "1.0", JSONObject())
        } catch (_: Exception) {
            return Result(false, error = "菜鸟驿站网络请求失败，请重试")
        }
        if (!res.ok) {
            if (res.retCode.contains("SESSION") || res.retCode.contains("LOGIN")) {
                return Result(false, error = "登录已过期，请重新登录菜鸟/淘宝")
            }
            return Result(false, error = "菜鸟驿站身份码获取失败（${res.retCode.ifEmpty { "网络异常" }}）")
        }
        return parseXnstData(res.json?.optJSONObject("data"))
    }

    private fun fetchViaH5(auth: TaobaoAuth): Result {
        val client = MtopClient(auth.cookieHeader)
        // Prefer native station endpoint (`h5_station` -> CS80) before Taobao-Guoguo (`h5_guoguo` -> CS10).
        // TAOBAO_GUOGUO (`CS20`) is never requested; it is rejected at stations.
        val attempts = listOf(
            Triple(API_STATION, "h5_station", JSONObject().put("appName", "GUOGUO").put("verifyVersion", "V2")),
            Triple(API_MINI_APP_ID, "h5_guoguo", JSONObject().put("appName", "TAOBAO").put("positionName", "GUOGUO")),
        )
        var failure = Result(false, error = UNAVAILABLE)
        for ((api, source, body) in attempts) {
            val res = try {
                client.call(api, "1.0", body)
            } catch (_: Exception) {
                failure = Result(false, error = "菜鸟网络请求失败，请重试")
                continue
            }
            if (!res.ok) {
                if (res.retCode.contains("SESSION") || res.retCode.contains("LOGIN")) {
                    return Result(false, error = "登录已过期，请重新登录菜鸟/淘宝")
                }
                continue
            }
            val model = res.json?.optJSONObject("data")?.optJSONObject("model")
            val parsed = parseModel(model, source)
            if (parsed.ok || model?.optBoolean("mobileExists", true) == false) return parsed
            if (model?.has("identityCode") == true) failure = parsed
        }
        return failure
    }
}
