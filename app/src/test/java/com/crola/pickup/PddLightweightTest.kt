package com.crola.pickup

import com.crola.pickup.hook.PddResponseQueue
import com.crola.pickup.model.Apps
import com.crola.pickup.standalone.pdd.PddWebSync
import com.crola.pickup.standalone.pdd.PddWebSync.Query
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PddLightweightTest {
    @Test fun scopeIsCheckedBeforeHostHooks() {
        assertTrue(Apps.acceptsProcess(Apps.PKG_PDD, Apps.PKG_PDD))
        for (suffix in listOf(":titan", ":support", ":push", ".other")) {
            assertFalse(Apps.acceptsProcess(Apps.PKG_PDD, Apps.PKG_PDD + suffix))
        }
        assertFalse(Apps.acceptsProcess(Apps.PKG_PDD, ""))
        assertTrue(Apps.acceptsProcess(Apps.PKG_CAINIAO, Apps.PKG_CAINIAO + ":other"))
    }

    @Test(timeout = 5000) fun slowParserNeverRunsOnCallerAndBurstIsBounded() {
        val caller = Thread.currentThread()
        val queue = PddResponseQueue()
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val ran = AtomicInteger()
        val onCaller = AtomicInteger()
        val body = "product-detail-" + "x".repeat(1024)
        queue.offer(body) {
            if (Thread.currentThread() === caller) onCaller.incrementAndGet()
            blocked.countDown()
            release.await(3, TimeUnit.SECONDS)
        }
        try {
            assertTrue(blocked.await(1, TimeUnit.SECONDS))
            repeat(100) { index ->
                queue.offer(body + index) {
                    if (Thread.currentThread() === caller) onCaller.incrementAndGet()
                    ran.incrementAndGet()
                    if (index == 99) finished.countDown()
                }
            }
        } finally {
            release.countDown()
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertEquals(0, onCaller.get())
        assertEquals(6, ran.get())
    }

    @Test fun popupIsLimitedToFirstPartyLogin() {
        assertTrue(PddWebSync.allowed(PddWebSync.LOGIN, true))
        assertTrue(PddWebSync.allowed(PddWebSync.HOME))
        assertFalse(PddWebSync.allowed(PddWebSync.HOME, true))
        listOf("http://m.pinduoduo.net/login.html", "https://m.pinduoduo.net.fake.test/login.html",
            "https://m.pinduoduo.net:8080/login.html", "https://user@m.pinduoduo.net/login.html",
            "https://mobile.yangkeduo.com/login.html", "javascript:alert(0)", "file:///login.html").forEach {
            assertFalse(it, PddWebSync.allowed(it, true))
        }
        assertTrue(Query.entries.all { it.url.startsWith(PddWebSync.ORIGIN + "/proxy/api/api/") })
    }

    @Test fun webOwnerMustBeUniqueAndComplete() {
        val sample = "pdd_user_id=10001; PDDAccessToken=synthetic=="
        assertEquals("10001", PddWebSync.owner(sample))
        for (bad in listOf("", "pdd_user_id=10001", "PDDAccessToken=synthetic", "$sample; pdd_user_id=2",
            "$sample; PDDAccessToken=other", "$sample\r\n", sample.replace("10001", "0"),
            sample.replace("10001", "unknown"), sample.replace("synthetic==", ""))) {
            assertNull(PddWebSync.owner(bad))
        }
    }

    @Test fun invalidAndEmptyAreDifferentResults() {
        val empty = JSONObject("""{"success":true,"result":{"combine_list":[]}}""")
        assertEquals(0, PddWebSync.result(Query.CABINET, 200, empty).getJSONArray("combine_list").length())
        val zero = JSONObject("""{"success":true,"result":{"count":0}}""")
        assertEquals(0, PddWebSync.result(Query.CABINET, 200, zero).getJSONArray("combine_list").length())
        assertThrows(PddWebSync.WebError::class.java) { PddWebSync.result(Query.STATION, 200, empty) }
        assertThrows(PddWebSync.WebError::class.java) { PddWebSync.result(Query.IDENTITY, 200, empty) }
        for (http in listOf(302, 401, 403, 429)) {
            val error = assertThrows(PddWebSync.WebError::class.java) { PddWebSync.result(Query.CABINET, http, empty) }
            assertTrue(error.stop)
        }
        val stale = JSONObject("""{"success":false,"error_code":"40001","error_msg":"do not show"}""")
        val failed = assertThrows(PddWebSync.WebError::class.java) { PddWebSync.result(Query.STATION, 200, stale) }
        assertTrue(failed.stop)
        assertFalse(failed.reason.contains("do not show"))
    }
}
