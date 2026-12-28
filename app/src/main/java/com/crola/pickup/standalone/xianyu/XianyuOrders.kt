package com.crola.pickup.standalone.xianyu

import com.crola.pickup.model.Apps
import com.crola.pickup.model.Goods
import com.crola.pickup.model.Parcel
import com.crola.pickup.model.Purchase
import org.json.JSONObject
import java.net.URI

/** Only the buyer's order list is a login signal. A login redirect or a public home page isn't. */
internal object XianyuOrders {
    const val LOGIN = "https://www.goofish.com/login"
    const val BOUGHT = "https://www.goofish.com/bought"
    const val KIND = "xianyu_h5"
    const val LABEL = "闲鱼网页登录"

    fun path(url: String?): String? = runCatching {
        if (!XianyuImport.allowed(url)) return null
        val u = URI(url.orEmpty())
        if (u.host != "www.goofish.com") return null
        u.rawPath.trimEnd('/').ifEmpty { "/" }
    }.getOrNull()

    // SPA navigation can change while evaluateJavascript is queued. Check origin and path again in JS.
    // Ignore forms, contact details, cookies, hidden attributes and all unrelated page text.
    const val READ = """
        (() => {
          if (window !== top || location.origin !== 'https://www.goofish.com' ||
              location.pathname.replace(/\/$/,'') !== '/bought' || !document.body) return null;
          const shown = e => e.getClientRects().length && getComputedStyle(e).visibility === 'visible';
          const body = document.body.innerText.slice(0,60000);
          if ([...document.querySelectorAll('iframe')].some(f => shown(f) && f.offsetHeight > 90 &&
              /mini_login|passport\.goofish\.com/.test(f.src)) ||
              /请先登录|登录后查看|登录后可见|扫码登录|短信登录|密码登录|(?:^|\n)\s*登录\s*(?:\n|$)/.test(body)) return {state:'login'};
          if (!/我买到的/.test(body) || !/待收货/.test(body) || !/待发货/.test(body) ||
              !/待付款|待评价/.test(body)) return null;
          const rows = [];
          const label = /(?:运单号|运单编号|快递单号|物流单号|物流编号)[为是：:\s]*([a-zA-Z0-9-]{8,40})(?![a-zA-Z0-9*＊•-])/g;
          const id = /订单(?:编号|号)[：:\s]*(\d{10,32})(?![\d*＊])/g;
          const active = /卖家已发货|等待买家收货|待收货|运输中|派送中|待取件/;
          const cards = new Set();
          const seen = new Set();
          for(const e of document.querySelectorAll('span,div,p,li,button,a,td')) {
            if (e.childElementCount > 2) continue;
            const t=(e.textContent || '').trim();
            if(t.length>100 || !/运单号|运单编号|快递单号|物流单号|物流编号|查看物流|卖家已发货|等待买家收货/.test(t)) continue;
            if(!shown(e)) continue;
            let candidate=null;
            for(let c=e, i=0; c && c!==document.body && i<10; c=c.parentElement, i++) {
              const text=c.innerText || '';
              if (text.length>2200 || /我的交易|我发布的|待付款\s*待发货/.test(text)) break;
              if ([...text.matchAll(label)].length>1 || [...text.matchAll(id)].length>1 ||
                  (text.match(/查看物流/g)||[]).length>1) break;
              if (text.match(label) || (active.test(text) && (/查看物流/.test(text) || text.match(id)))) candidate=c;
            }
            if(candidate) cards.add(candidate);
            if(cards.size>=32) break;
          }
          for(const card of cards) {
            const text=card.innerText;
            if (/虚拟商品|无需物流|当面交易|交易关闭|退款成功|待发货|待付款/.test(text)) continue;
            const waybill=[...text.matchAll(label)][0]?.[1] || '';
            let order=[...text.matchAll(id)][0]?.[1] || '';
            if(!order) {
              const ids = new Set();
              for(const link of card.querySelectorAll('a[href]')) {
                 const u = new URL(link.href, location.href);
                 const v = u.searchParams.get('orderId');
                 if(u.origin===location.origin && /^\/order/.test(u.pathname) && /^\d{10,32}$/.test(v)) ids.add(v);
              }
              if(ids.size===1) order=[...ids][0];
            }
            if (!waybill && (!order || !active.test(text) || /交易成功|已签收|完成|退货/.test(text))) continue;
            const key = waybill || order;
            if (seen.has(key)) continue;
            seen.add(key);
            const pics=[...card.querySelectorAll('img')].filter(e => shown(e) && e.clientWidth>=48 && e.clientHeight>=48);
            const pic=pics.length===1 ? pics[0] : null;
            const title=card.querySelector('[class*="itemTitle"],[class*="item-title"],[class*="goodsTitle"],[class*="goods-title"]');
            const name=((title && shown(title) && title.innerText) || pic?.alt || '').trim().slice(0,100);
            const carrier=(text.match(/(?:中通|圆通|申通|韵达|顺丰|极兔|京东|邮政|德邦|菜鸟|百世)(?:速递|快递|速运|物流|快运)?/)||[])[0] || '';
            const state=(text.match(/已签收|已取件|待取件|派送中|运输中/)||[])[0] || '运输中';
            const pickup=(text.match(/取件码[为是：:\s]*[A-Z0-9-]{4,18}(?![A-Z0-9*＊-])/)||[])[0] || '';
            rows.push({order,waybill,name,image:pic?.currentSrc || '',state,carrier,pickup});
          }
          return {state:'bought', rows};
        })()
    """

    class Snapshot(val loginRequired: Boolean, val parcels: List<Parcel>)

    fun parse(url: String?, result: String?, uid: String): Snapshot? {
        if (uid.isBlank() || path(url) != "/bought" || result == null || result.length > 100_000) return null
        val data = runCatching { JSONObject(result) }.getOrNull() ?: return null
        if (data.optString("state") == "login") return Snapshot(true, emptyList())
        if (data.optString("state") != "bought") return null
        val rows = data.optJSONArray("rows") ?: return null
        val parcels = (0 until minOf(32, rows.length())).mapNotNull { i ->
            val obj = rows.optJSONObject(i) ?: return@mapNotNull null
            val order = obj.optString("order").takeIf { it.matches(Regex("[0-9]{10,32}")) }
            val waybill = obj.optString("waybill")
            val title = obj.optString("name").trim().take(100)
            val image = XianyuImport.image(obj.optString("image"))
            val items = if (title.isBlank() && image.isBlank()) emptyList() else listOf(Goods(title, image = image))
            val state = obj.optString("state").takeIf { it in setOf("已签收","已取件","待取件","派送中","运输中") }
                ?: return@mapNotNull null
            val key = order?.let { "xianyu:$uid:order:$it" }
            if (waybill.isBlank()) {
                // A shipped order is useful without a tracking number. Never substitute its order ID.
                if (key == null || items.isEmpty() || state.startsWith("已")) return@mapNotNull null
                Parcel(key, Apps.XIANYU, uid, LABEL, "", status = state, updatedAt = System.currentTimeMillis(),
                    purchase = Purchase("闲鱼", items))
            } else {
                if (!waybill.matches(Regex("[a-zA-Z0-9-]{8,40}"))) return@mapNotNull null
                val lines = listOf("运单号 $waybill", state, obj.optString("carrier").take(16), obj.optString("pickup").take(32))
                val row = XianyuImport.parse(lines.joinToString("\n"), allowBare = false) ?: return@mapNotNull null
                row.copy(key = key ?: "xianyu:$uid:${row.trackingNo}", accountUid = uid, accountLabel = LABEL,
                    purchase = Purchase("闲鱼", items))
            }
        }.distinctBy { it.trackingNo.ifBlank { it.key } }
        return Snapshot(false, parcels)
    }
}
