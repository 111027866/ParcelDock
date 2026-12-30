package com.crola.pickup

import com.crola.pickup.model.Apps
import com.crola.pickup.standalone.pdd.PddQr
import com.crola.pickup.standalone.pdd.PddWebSync
import com.crola.pickup.standalone.pdd.PddWebSync.Query
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.OutboundChannel
import com.crola.pickup.ui.PickupController
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class PddWebSyncTest {
    private lateinit var db: PickupDb
    private val now = System.currentTimeMillis()
    private val tn = "TEST0000001234"
    private val code = "15-3-0056"
    private val identity = "dd" + "0".repeat(27)
    private val station get() = JSONObject("""{"package_list":[{"tracking_number":"$tn","verify_code":"$code","address":"示例驿站"}]}""")
    private val cabinet get() = JSONObject("""{"combine_list":[{"company_name":"示例驿站",
        "combine_track_list":[{"tracking_number":"$tn","pick_code":"$code"}]}]}""")

    @Before fun prepare() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.deleteDatabase(PickupDb.NAME)
        db = PickupDb(ctx)
    }

    @After fun close() = db.close()

    private fun add(uid: String, profile: String) = run {
        db.savePddWebLogin(uid, profile, now)
        db.pddWebLogins().single { it.uid == uid }
    }

    @Test fun loginScannerIsExplicitAndNeverCarriesTheCode() {
        val intent = PddQr.scanIntent()
        assertEquals(Apps.PKG_PDD, intent.`package`)
        assertEquals("/qr_scan.html", intent.data?.path)
        assertEquals(setOf("show_album_button"), intent.data?.queryParameterNames)
        assertNull(intent.extras)
    }

    @Test fun upgradePreservesNativeCredentialAndSeparateProfiles() {
        db.upsertCredential(Apps.PDD, "101", "synthetic", "pdd_access_token", now)
        db.writableDatabase.execSQL("DROP TABLE pdd_web")
        db.writableDatabase.version = 14
        db.close()
        db = PickupDb(RuntimeEnvironment.getApplication())
        assertEquals(15, db.writableDatabase.version)
        val a = add("101", "web_a")
        val b = add("102", "web_b")
        assertEquals(2, db.accounts().size)
        assertEquals("", a.token)
        assertThrows(IllegalArgumentException::class.java) { add("103", "web_a") }
        assertEquals("web_a", db.savePddWebLogin("101", "new_a", now + 1))
        assertFalse(db.deletePddWebLogin(a))
        assertEquals(setOf("new_a", "web_b"), db.pddWebLogins().map { it.webProfile }.toSet())
        assertTrue(db.deletePddWebLogin(b))
        assertEquals("synthetic", db.credentials(Apps.PDD).single().token)
    }

    @Test fun webQueriesDeduplicateWithinAccountAndDoNotMixAccounts() {
        for (row in listOf(add("101", "web_a"), add("102", "web_b"))) {
            val snapshot = PddWebSync.read(db, row) { if (it == Query.CABINET) cabinet else station }
            assertTrue(snapshot.verified)
            assertEquals(1, snapshot.summary.withCode)
            repeat(2) { PddWebSync.store(db, row, snapshot) }
        }
        assertEquals(setOf("101","102"), db.parcels().map { it.accountUid }.toSet())
        assertEquals(2, db.parcels().size)
        assertEquals(code, db.parcels("101").single().pickupCode)
        db.deleteAccount(Apps.PDD, "101")
        assertEquals("102", db.pddWebLogins().single().uid)
        assertEquals("102", db.parcels().single().accountUid)
    }

    @Test fun failedOrDelayedRequestsCannotRestoreOrReplaceDeletedLogin() {
        val a = add("101", "web_a")
        val result = PddWebSync.read(db, a) { if (it == Query.CABINET) throw IOException() else station }
        assertTrue(result.verified)
        assertTrue(result.summary.error.isNotBlank())
        assertEquals(code, result.rows.single().pickupCode)
        db.deleteAccount(Apps.PDD, a.uid)
        assertTrue(PddWebSync.store(db, a, result).error.isNotBlank())
        assertTrue(db.accounts().isEmpty())
        assertTrue(db.parcels().isEmpty())
        add("101", "new_a")
        assertEquals(0, PddWebSync.store(db, a, result).parcels)
        assertTrue(db.parcels().isEmpty())
    }

    @Test fun expirationStopsPollingButRealEmptyListVerifiesLogin() {
        val a = add("101", "web_a")
        var queries = 0
        val bad = PddWebSync.read(db, a) {
            queries++
            PddWebSync.result(it, 200, JSONObject("""{"error_code":40001}"""))
        }
        assertFalse(bad.verified)
        assertEquals(1, queries)
        val signedOut = PddWebSync.read(db, a) {
            if (it == Query.CABINET) cabinet else PddWebSync.result(it, 401, null)
        }
        assertFalse(signedOut.verified)
        assertTrue(signedOut.rows.isEmpty())
        val empty = PddWebSync.read(db, a) {
            if (it == Query.CABINET) JSONObject("""{"combine_list":[]}""") else JSONObject("""{"package_list":[]}""")
        }
        assertTrue(empty.verified)
        assertEquals(0, empty.summary.parcels)
        assertEquals("", empty.summary.error)
    }

    @Test fun emptyCabinetDoesNotBlockPhotosWaybillsOrActiveOrders() {
        val a = add("101", "web_a")
        val picture = "https://img.pddpic.com/synthetic.jpg"
        val result = PddWebSync.read(db, a) {
            when (it) {
                Query.CABINET -> PddWebSync.result(it, 200, JSONObject("""{"result":{"count":0}}"""))
                Query.STATION -> JSONObject("""{"package_out_list":[{"shipping_name":"示例快递","tracking_number":"$tn",
                    "pic_url":"$picture","jump_url":"example?order_sn=ORD001"}]}""")
                Query.ORDERS -> JSONObject("""{"orders":[{"order_sn":"ORD001","tracking_number":"$tn",
                    "orders":[{"order_sn":"SPLIT001","goods_name":"书签","tracking_number":"$tn"}]},
                    {"order_sn":"ORD002","tracking_number":"TEST0000005566","order_status_prompt":"待收货",
                        "shipping_time":$now,"goods_name":"收纳袋","shipping_name":"示例快递"},
                    {"order_sn":"ORD003","tracking_number":"TEST0000008888","order_status_prompt":"交易成功",
                        "shipping_time":$now,"goods_name":"已完成商品"}]}""")
                else -> error("unexpected query")
            }
        }
        assertEquals(2, result.rows.size)
        PddWebSync.store(db, a, result)
        val rows = db.parcels("101")
        val history = rows.single { it.trackingNo == tn }
        assertEquals("书签", history.purchase.items.single().name)
        assertEquals(picture, history.purchase.cover)
        assertEquals("示例快递", history.carrier)
        assertEquals("已取件", history.status)
        assertEquals("运输中", rows.single { it.trackingNo == "TEST0000005566" }.status)
    }

    @Test fun staleOrConflictingOrdersDoNotReplaceStationData() {
        val a = add("101", "web_a")
        val result = PddWebSync.read(db, a) {
            when (it) {
                Query.CABINET -> cabinet
                Query.STATION -> station
                Query.ORDERS -> JSONObject("""{"orders":[
                    {"order_sn":"ORDER01","tracking_number":"$tn","goods_name":"歧义甲"},
                    {"order_sn":"ORDER02","tracking_number":"$tn","goods_name":"歧义乙"},
                    {"order_sn":"ORDER03","tracking_number":"OTHER000999","order_time":1000000000,
                     "order_status_prompt":"待收货","goods_name":"旧订单"}]}""")
                else -> error("unexpected query")
            }
        }
        assertEquals(code, result.rows.single().pickupCode)
        assertTrue(result.rows.single().purchase.items.isEmpty())
    }

    @Test fun firstSyncFailureRollsBackReauthorization() {
        val a = add("101", "web_a")
        assertThrows(IllegalStateException::class.java) {
            db.savePddWebLogin(a.uid, "web_b", now + 1) { error("failed to save first page") }
        }
        assertEquals("web_a", db.pddWebLogins().single().webProfile)
    }

    @Test fun logoutDuringOptionalOrderLookupDiscardsSnapshot() {
        val row = add("101", "web_a")
        val snapshot = PddWebSync.read(db, row) {
            when (it) {
                Query.CABINET -> cabinet
                Query.STATION -> station
                else -> PddWebSync.result(it, 401, null)
            }
        }
        assertFalse(snapshot.verified)
        assertTrue(snapshot.rows.isEmpty())
    }

    @Test fun userSwitchHidesOldBarcodeAndLogoutInvalidatesIt() = runBlocking {
        val a = add("101", "web_a")
        add("102", "web_b")
        db.savePddIdentity(identity, now + 60_000, a.uid)
        val controller = PickupController { db }
        controller.refresh(silent = true)
        controller.select("pdd|101")
        assertEquals(identity, controller.outboundInfo(OutboundChannel.PDD, now).code)
        controller.select("pdd|102")
        assertEquals("", controller.outboundInfo(OutboundChannel.PDD, now).code)
        assertTrue(db.deletePddWebLogin(a))
        assertEquals("", db.config().pddIdentityCode)
        db.clearAll()
        assertTrue(db.pddWebLogins().isEmpty())
    }
}
