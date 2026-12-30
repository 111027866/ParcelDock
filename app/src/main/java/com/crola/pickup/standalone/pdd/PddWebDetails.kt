package com.crola.pickup.standalone.pdd

import com.crola.pickup.core.ParcelFields
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Goods
import com.crola.pickup.model.Parcel
import com.crola.pickup.model.Purchase
import com.crola.pickup.store.ParcelTime
import org.json.JSONObject

/** Match within one verified account, by full shipment or order number only. */
internal object PddWebDetails {
    private val orderNumber = Regex("[A-Za-z0-9-]{6,64}")
    private val orderLink = Regex("""[?&]order_sn=([A-Za-z0-9-]{6,64})(?:[&#]|$)""")
    private val active = Regex("待收货|待取件|已发货|运输中|派送中")
    private val closed = Regex("已取消|已关闭|交易关闭|已完成|交易成功|已收货|退款|退货|待发货|待付款|已签收|已取件")

    private class Order(val row: PddStandalone.OrderEntry) {
        val json = row.json
        val sn = json.optString("order_sn").takeIf(orderNumber::matches).orEmpty()
        val parent = json.optString("parent_order_sn").takeIf(orderNumber::matches).orEmpty()
        val meta = PddStandalone.extractOrderShippingMeta(json)
        val tracking = meta.trackingNo
        val carrier = json.optString("shipping_name").takeUnless { it == "null" }.orEmpty().ifBlank { meta.hintCarrier }
        fun matches(id: String) = id.isNotEmpty() && (id == sn || id == parent)
    }

    /** A split order can repeat its waybill on the wrapper and all children. */
    private fun select(matches: List<Order>): Order? {
        matches.singleOrNull()?.let { return it }
        if (matches.isEmpty() || matches.map { it.parent.ifEmpty { it.sn } }.distinct().size != 1 ||
            matches.any { it.sn.isEmpty() } || matches.map { it.tracking }.filter(String::isNotEmpty).distinct().size > 1) return null
        val children = matches.filter { (it.json.optJSONArray("orders")?.length() ?: 0) == 0 }
        val best = matches.maxBy { (if (it.tracking.isNotEmpty()) 2 else 0) + (if (it.carrier.isNotEmpty()) 1 else 0) }
        val items = children.flatMap { it.row.purchase.items }.distinct().take(8)
        return if (items.isEmpty()) best else Order(best.row.copy(purchase = Purchase("拼多多", items)))
    }

    fun enrich(rows: List<Parcel>, orders: List<PddStandalone.OrderEntry>, uid: String, label: String, now: Long): List<Parcel> {
        val details = orders.map(::Order)
        val tracked = details.filter { it.tracking.isNotEmpty() }.groupBy { it.tracking }
        val reserved = mutableSetOf<String>()
        val enriched = rows.map { parcel ->
            val info = runCatching { JSONObject(parcel.raw) }.getOrNull()
            val sn = info?.optString("order_sn")?.takeIf(orderNumber::matches)
                ?: orderLink.find(info?.optString("jump_url").orEmpty())?.groupValues?.get(1).orEmpty()
            val image = Purchase.safeImage(info?.optString("pic_url").orEmpty())
            val fallback = if (image.isBlank()) parcel.purchase else
                parcel.purchase.fill(Purchase(items = listOf(Goods("", image = image))))
            val tracking = ParcelFields.tracking(parcel.trackingNo)
            val candidates = if (tracking.isNotEmpty()) tracked[tracking].orEmpty().filter { order ->
                sn.isEmpty() || order.sn.isEmpty() || order.matches(sn)
            } else emptyList()
            val match = select(candidates) ?: select(details.filter { order ->
                order.matches(sn) && (tracking.isEmpty() || order.tracking.isEmpty() || order.tracking == tracking)
            })
            reserved += tracking
            if (match == null) return@map parcel.copy(purchase = fallback)
            reserved += match.tracking
            val code = if (ParcelFields.collected(parcel.status)) "" else match.meta.hintPickupCode
            parcel.copy(
                purchase = match.row.purchase.fill(fallback),
                carrier = parcel.carrier.ifBlank { match.carrier },
                trackingNo = tracking.ifEmpty { match.tracking },
                pickupCode = parcel.pickupCode.ifBlank { code },
                codeType = parcel.codeType.ifBlank { if (code.isNotEmpty()) "pickup_code" else "" },
                status = if (code.isNotEmpty()) "待取件" else parcel.status,
            )
        }
        val incoming = tracked.filterKeys { it !in reserved }.values.mapNotNull {
            select(it)?.let { order -> transit(order, uid, label, now) }
        }
        return ParcelFields.combine(enriched + incoming)
    }

    /** Only import dated, active shipments. A historical order list alone is not proof of delivery. */
    private fun transit(order: Order, uid: String, label: String, now: Long): Parcel? {
        val o = order.json
        val prompt = o.optString("order_status_prompt")
        val hint = order.meta.expressHintMsg
        if (order.sn.isEmpty() || closed.containsMatchIn(prompt) || ParcelFields.collected(hint) ||
            o.optInt("shipping_status") == 2 || o.optInt("status") == 4 || o.optInt("combined_order_status") == 4 ||
            (!active.containsMatchIn(prompt) && !order.row.fromUnreceived && order.meta.hintStatus.isBlank())) return null
        val key = "pdd:${order.sn}"
        val time = ParcelTime.parseDateTime(o.optString("shipping_time")).takeIf { it > 0 }
            ?: ParcelTime.parseDateTime(o.optString("order_time")).takeIf { it > 0 }
            ?: ParcelTime.eventTimeMs("", key).coerceAtMost(now)
        if (time <= 0 || time > now + 300_000 || ParcelTime.isOlderThan(time, ParcelTime.MAX_AGE_MS, now)) return null
        val code = order.meta.hintPickupCode
        val status = when {
            code.isNotBlank() || ParcelFields.awaitingPickup(hint) || prompt.contains("待取件") -> "待取件"
            order.meta.hintStatus == "派送中" || prompt.contains("派送中") -> "派送中"
            else -> "运输中"
        }
        return Parcel(key, Apps.PDD, uid, label, code, codeType = if (code.isBlank()) "" else "pickup_code",
            stationName = ParcelFields.extractStationFromText(hint), carrier = order.carrier,
            trackingNo = order.tracking, status = status, updatedAt = time, purchase = order.row.purchase)
    }
}
