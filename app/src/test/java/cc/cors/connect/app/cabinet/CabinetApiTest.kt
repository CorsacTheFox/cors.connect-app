package cc.cors.connect.app.cabinet

import cc.cors.connect.app.R
import cc.cors.connect.app.cabinet.CabinetApi.ApiException
import cc.cors.connect.app.cabinet.CabinetApi.Response
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class CabinetApiTest {

    private class MemoryTokens(@Volatile override var access: String, @Volatile override var refresh: String) : CabinetApi.TokenStore {
        override fun save(access: String, refresh: String) { this.access = access; this.refresh = refresh }
        override fun clear() = save("", "")
    }

    private val realTokens = CabinetApi.tokens
    private val realHttp = CabinetApi.http
    private val tokens = MemoryTokens("old", "r1")
    private val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Before
    fun setUp() { CabinetApi.tokens = tokens }

    @After
    fun tearDown() { CabinetApi.tokens = realTokens; CabinetApi.http = realHttp }

    private fun json(code: Int, text: String) = Response(code, if (text.startsWith("[")) JSONArray(text) else JSONObject(text))

    private fun server(answer: (path: String, body: JSONObject?, token: String?) -> Response) {
        CabinetApi.http = { method, path, body, token, _ -> calls += "$method $path"; answer(path, body, token) }
    }

    @Test
    fun parallelCallsRefreshOnce() {
        val n = 6
        val allRejected = CountDownLatch(n)
        server { path, body, token ->
            when {
                path == "/auth/refresh" && body!!.getString("refresh_token") == "r1" -> json(200, """{"access_token":"new","refresh_token":"r2"}""")
                path == "/auth/refresh" -> json(401, """{"detail":"refresh expired"}""")
                token == "new" -> json(200, """{"id":1}""")
                else -> { allRejected.countDown(); allRejected.await(5, TimeUnit.SECONDS); json(401, """{"detail":"invalid token"}""") }
            }
        }
        val results = Collections.synchronizedList(mutableListOf<Int>())
        (1..n).map { thread { results += CabinetApi.me().getInt("id") } }.forEach { it.join() }
        assertEquals(List(n) { 1 }, results)
        assertEquals(1, calls.count { it == "POST /auth/refresh" })
        assertEquals("r2", tokens.refresh)
    }

    @Test
    fun rejectedRefreshEndsTheSession() {
        server { _, _, _ -> json(401, """{"detail":"refresh expired"}""") }
        val e = assertThrows(ApiException::class.java) { CabinetApi.me() }
        assertFalse(CabinetApi.signedIn)
        assertEquals(R.string.sub_err_session, CabinetApi.errorText(e))
    }

    @Test
    fun lostConnectionKeepsTheSession() {
        tokens.access = ""
        server { _, _, _ -> throw ApiException(0) }
        val e = assertThrows(ApiException::class.java) { CabinetApi.me() }
        assertTrue(CabinetApi.signedIn)
        assertEquals(R.string.sub_err_network, CabinetApi.errorText(e))
    }

    @Test
    fun signOutForgetsTokensEvenOffline() {
        server { _, _, _ -> throw ApiException(0) }
        CabinetApi.signOut()
        assertFalse(CabinetApi.signedIn)
        assertEquals(listOf("POST /auth/logout"), calls)
    }

    @Test
    fun deepLink() {
        server { _, _, _ -> json(200, """{"token":"T","url":"https://t.me/bot?start=login_T","expires_in":600}""") }
        val link = CabinetApi.requestDeepLink()
        assertEquals("tg://resolve?domain=bot&start=login_T", link.telegramUrl)

        server { _, _, _ -> json(200, """{"status":"pending"}""") }
        assertEquals(CabinetApi.PollState.PENDING, CabinetApi.pollDeepLink("T"))
        server { _, _, _ -> json(410, """{"detail":"expired"}""") }
        assertEquals(CabinetApi.PollState.EXPIRED, CabinetApi.pollDeepLink("T"))
        assertEquals("r1", tokens.refresh)
        server { _, _, _ -> json(200, """{"status":"ok","access_token":"a","refresh_token":"b"}""") }
        assertEquals(CabinetApi.PollState.DONE, CabinetApi.pollDeepLink("T"))
        assertEquals("b", tokens.refresh)
    }

    @Test
    fun buy() {
        server { _, _, _ -> json(200, """{"status":"paid","subscription":{}}""") }
        assertNull(CabinetApi.buy(1, 30))
        server { _, _, _ -> json(200, """{"status":"payment_required","payment_id":7,"payment_url":"https://pay/7"}""") }
        assertEquals(CabinetApi.Payment(7, "https://pay/7"), CabinetApi.buy(1, 30))
        server { _, _, _ -> json(200, """{"status":"payment_required","payment_id":7,"payment_url":null}""") }
        assertEquals(R.string.sub_err_provider, CabinetApi.errorText(assertThrows(ApiException::class.java) { CabinetApi.buy(1, 30) }))
        server { _, _, _ -> json(403, """{"detail":"terms not accepted"}""") }
        assertEquals(CabinetApi.TERMS_NOT_ACCEPTED, assertThrows(ApiException::class.java) { CabinetApi.buy(1, 30) }.detail)
    }

    @Test
    fun paymentStates() {
        fun state(text: String): CabinetApi.PaymentState { server { _, _, _ -> json(200, text) }; return CabinetApi.paymentState(7) }
        assertEquals(CabinetApi.PaymentState.WAITING, state("""{"status":"PENDING","is_paid":false}"""))
        assertEquals(CabinetApi.PaymentState.PAID, state("""{"status":"CONFIRMED","is_paid":true}"""))
        assertEquals(CabinetApi.PaymentState.FAILED, state("""{"status":"CANCELED","is_paid":false}"""))
    }

    @Test
    fun amountDue() {
        assertEquals(0, CabinetApi.amountDue(10_000, 10_000))
        assertEquals(7_000, CabinetApi.amountDue(10_000, 3_000))
        assertEquals(100, CabinetApi.amountDue(10_000, 9_950))
    }

    @Test
    fun jsonNullIsEmptyText() {
        assertEquals("", JSONObject("""{"a":null}""").text("a"))
        assertEquals("", JSONObject("{}").text("a"))
    }
}
