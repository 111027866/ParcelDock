package com.crola.pickup

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.model.Purchase
import com.crola.pickup.standalone.xianyu.XianyuActivity
import com.crola.pickup.standalone.xianyu.XianyuImport
import com.crola.pickup.standalone.xianyu.XianyuOrders
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.PickupController
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class XianyuTest {
    private val tn = "TEST0000001234"

    @Test fun explicitWaybillOnly() {
        assertEquals(tn, XianyuImport.parse(tn)?.trackingNo)
        assertNull(XianyuImport.parse(tn, allowBare = false))
        for (s in listOf("订单编号 $tn", "物流单号 TEST0000****", "13800000000", "运单号 $tn 验证码 1234",
            "运单号 $tn 快递单号 TEST9999999999", "XNST" + "0".repeat(15))) {
            assertNull(XianyuImport.parse(s))
        }
        assertTrue(XianyuImport.allowed(XianyuImport.HOME))
        assertFalse(XianyuImport.allowed("https://www.goofish.com.example.org/"))
        assertFalse(XianyuImport.allowed("https://login.taobao.com/"))
        assertFalse(XianyuImport.allowed("http://www.goofish.com/"))
        assertFalse(XianyuImport.allowed("https://www.goofish.com@evil.example/"))
    }

    @Test fun reviewExtractsOnlyDisplayedFields() {
        val sample = "商品名称：示例相机\n中通快递\n运单号：$tn\n待取件 取件码 12-3-4567"
        val p = requireNotNull(XianyuImport.parse(sample, "//img.alicdn.com/example.jpg"))
        assertEquals("12-3-4567", p.pickupCode)
        assertEquals("中通快递", p.carrier)
        assertEquals("示例相机", p.purchase.items.single().name)
        assertEquals("https://img.alicdn.com/example.jpg", p.purchase.cover)
        assertEquals("", p.raw)
        assertEquals("", XianyuImport.parse(sample, "https://img.example.org/file")?.purchase?.cover)
        assertNull(XianyuImport.review(p, "相机", p.carrier, "验证码 123456"))
        assertEquals("闲鱼", Purchase.from(JSONObject("""{"orderSource":"goofish"}""")).platform)
    }

    @Test fun buyerPageRequiredEvenForAnEmptyAccount() {
        val bought = XianyuOrders.BOUGHT
        val empty = """{"state":"bought","rows":[]}"""
        for (page in listOf(XianyuOrders.LOGIN, XianyuImport.HOME, "https://www.goofish.com.example.org/bought",
            "https://www.goofish.com/sold", "$bought/../login", "$bought%2fother", "http://www.goofish.com/bought")) {
            assertNull(XianyuOrders.parse(page, empty, "test"))
        }
        assertNull(XianyuOrders.parse(bought, """{"state":"loading"}""", "test"))
        assertTrue(XianyuOrders.parse(bought, """{"state":"login"}""", "test")!!.loginRequired)
        val valid = XianyuOrders.parse("$bought?from=login", empty, "test")!!
        assertFalse(valid.loginRequired)
        assertTrue(valid.parcels.isEmpty())
    }

    @Test fun webSyncDoesNotConfuseOrderWithWaybillOrRecoverDeletedLogin() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(PickupDb.NAME)
        val db = PickupDb(app)
        try {
            val uid = "xy_example"
            fun parse(number: String) = XianyuOrders.parse(XianyuOrders.BOUGHT,
                """{"state":"bought","rows":[
                    {"order":"100000000001","waybill":"$number","name":"相机","state":"运输中","image":"//img.alicdn.com/a.jpg"},
                    {"waybill":"AB1234****","state":"运输中"},{"waybill":"13800000000","state":"派送中"}
                ]}""", uid)!!.parcels
            val order = parse("")
            assertEquals("", order.single().trackingNo)
            assertEquals("相机", order.single().purchase.items.single().name)
            assertTrue(db.saveXianyuWeb(uid, order, true))
            val meta = db.credentials(Apps.XIANYU).single()
            assertEquals(XianyuOrders.KIND, meta.kind)
            assertTrue(meta.token.isEmpty())
            val tracked = parse(tn)
            assertEquals(order.single().key, tracked.single().key)
            repeat(2) { assertTrue(db.saveXianyuWeb(uid, tracked, false)) }
            assertEquals(tn, db.parcels(uid).single().trackingNo)
            assertEquals("https://img.alicdn.com/a.jpg", db.parcels(uid).single().purchase.cover)
            assertFalse(db.saveXianyuWeb("other", emptyList(), true))
            db.deleteAccount(Apps.XIANYU, uid)
            assertFalse(db.saveXianyuWeb(uid, tracked, false))
            assertTrue(db.parcels(uid).isEmpty())
        } finally { db.close() }
    }

    @Test fun repeatedImportsAndStationRowsShowOneItem() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(PickupDb.NAME)
        val db = PickupDb(app)
        try {
            val row = requireNotNull(XianyuImport.parse(tn))
            val station = Parcel("cn:test", Apps.CAINIAO, "test", "示例", "12-3-4567", trackingNo = tn,
                status = "待取件", updatedAt = System.currentTimeMillis())
            db.upsertAccount(Apps.CAINIAO, "test", "示例", "", station.updatedAt)
            db.upsertParcels(listOf(station))
            repeat(2) { assertTrue(db.importXianyu(row)) }
            assertEquals("12-3-4567", db.parcels(row.accountUid).single().pickupCode)
            val controller = PickupController { db }
            controller.refresh(silent = true)
            assertEquals("闲鱼", controller.defaultAllUis.single().parcel.purchase.platform)
            assertEquals(2, db.accounts().size)
            assertTrue(db.credentials(Apps.XIANYU).isEmpty())
            db.dismissParcel(row.key)
            assertFalse(db.importXianyu(row))
        } finally { db.close() }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "sw411dp-w411dp-h891dp-mdpi")
class XianyuEntryTest {
    @get:Rule val ui = createAndroidComposeRule<XianyuActivity>()
    @Test fun opensH5WithoutManualInput() {
        ui.onNodeWithText("闲鱼登录").assertIsDisplayed()
        ui.onNodeWithText("官方 H5 · 我买到的").assertIsDisplayed()
        ui.onNode(hasSetTextAction()).assertDoesNotExist()
        ui.onNodeWithText("识别并核对").assertDoesNotExist()
    }
}
