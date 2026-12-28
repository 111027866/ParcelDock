package com.crola.pickup.standalone.xianyu

import com.crola.pickup.core.JsonScan
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Goods
import com.crola.pickup.model.Parcel
import com.crola.pickup.model.Purchase
import java.net.URI

/** Normalize individual shipments without storing page content. */
internal object XianyuImport {
    const val HOME = "https://www.goofish.com/"
    private val shops = setOf("www.goofish.com", "goofish.com", "h5.m.goofish.com", "m.goofish.com")
    private val logins = setOf("passport.goofish.com", "login.taobao.com", "login.m.taobao.com", "passport.taobao.com")
    private val label = Regex("""(?:运单号|运单编号|快递单号|物流单号|物流编号)[为是：:\s]*""")
    private val number = Regex("""^[a-zA-Z0-9-]{8,40}(?![a-zA-Z0-9*＊•-])""")
    private val title = Regex("""(?:商品名称|商品标题|宝贝名称)[：:\s]+([^\r\n]{1,100})""")
    private val invalid = Regex("验证码|动态密码|登录密码|支付密码|身份码|出库码|XNST|CS80", RegexOption.IGNORE_CASE)

    fun allowed(url: String?, navigation: Boolean = false) = runCatching {
        val u = URI(url.orEmpty())
        u.scheme == "https" && u.rawUserInfo == null && u.port in listOf(-1, 443) &&
            (u.host in shops || navigation && u.host in logins)
    }.getOrDefault(false)

    fun parse(input: String, picture: String = "", allowBare: Boolean = true): Parcel? {
        if (input.length !in 8..4096 || invalid.containsMatchIn(input)) return null
        val text = input.trim()
        val labels = label.findAll(text).toList()
        val raw = when {
            labels.isEmpty() && allowBare -> number.matchEntire(text)?.value
            labels.size == 1 -> number.find(text.substring(labels.single().range.last + 1))?.value
            else -> null
        } ?: return null
        val tn = ParcelFields.tracking(raw).takeIf { it.count(Char::isDigit) >= 6 } ?: return null
        val picked = ParcelFields.collected(text)
        val code = if (picked) "" else ParcelFields.noticeCode(text, tn)
        val state = when {
            picked -> "已签收"
            code.isNotEmpty() || ParcelFields.awaitingPickup(text) -> "待取件"
            text.contains("派送中") -> "派送中"
            else -> "运输中"
        }
        val name = title.find(text)?.groupValues?.get(1)?.trim().orEmpty()
        val image = image(picture)
        val items = if (name.isEmpty() && image.isEmpty()) emptyList() else listOf(Goods(name, image = image))
        return Parcel("xianyu:$tn", Apps.XIANYU, "xianyu_local", "闲鱼导入", code,
            codeType = if (code.isEmpty()) "" else "pickup_code", trackingNo = tn,
            carrier = JsonScan.extractCarrierFromHint(text), stationName = ParcelFields.extractStationFromText(text),
            status = state, updatedAt = System.currentTimeMillis(), purchase = Purchase("闲鱼", items))
    }

    fun image(picture: String): String = Purchase.safeImage(picture).takeIf { url ->
        val host = runCatching { URI(url).host }.getOrNull().orEmpty()
        host == "alicdn.com" || host.endsWith(".alicdn.com")
    }.orEmpty()

    fun review(row: Parcel, name: String, carrier: String, code: String): Parcel? {
        val cleaned = code.trim()
        val pickup = if (cleaned.isEmpty()) "" else ParcelFields.noticeCode(cleaned, row.trackingNo)
            .takeIf { it.isNotEmpty() && !ParcelFields.collected(row.status) } ?: return null
        val product = Goods(name.trim().take(100), image = row.purchase.cover)
        val items = if (product.name.isBlank() && product.image.isBlank()) emptyList() else listOf(product)
        return row.copy(carrier = carrier.trim().take(24), pickupCode = pickup,
            codeType = if (pickup.isBlank()) "" else "pickup_code",
            status = if (pickup.isNotEmpty()) "待取件" else row.status, purchase = Purchase("闲鱼", items))
    }
}
