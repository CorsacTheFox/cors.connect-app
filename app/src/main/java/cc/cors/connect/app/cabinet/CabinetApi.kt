package cc.cors.connect.app.cabinet

import cc.cors.connect.app.R
import cc.cors.connect.app.util.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** String field, "" when absent or JSON null (plain optString gives "null" on Android). */
fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)

/**
 * Minimal client for the Cors.Connect cabinet API (miniapp.cors-fox.cc, `/api/...`):
 * sign-in (bot deep link, email, Google), subscription, purchase, balance
 * top-up, devices. All calls are blocking — run them off the main thread.
 *
 * A 401 triggers one silent token refresh before giving up.
 */
object CabinetApi {

    const val CABINET_URL = "https://miniapp.cors-fox.cc"
    private const val BASE = "$CABINET_URL/api"
    private const val TIMEOUT_MS = 15_000
    /** Buying waits for the panel and the payment provider on the server side. */
    private const val PAY_TIMEOUT_MS = 60_000
    /** Traffic is optional decoration: do not hold the screen for it. */
    private const val OVERVIEW_TIMEOUT_MS = 6_000
    private const val MIN_PAYMENT_KOPEKS = 100L
    const val MAX_TOPUP_KOPEKS = 5_000_000L
    const val TERMS_NOT_ACCEPTED = "terms not accepted"

    /** Raw response: [code] plus parsed JSON (object or array) when present. */
    class Response(val code: Int, val body: Any?) {
        val ok get() = code in 200..299
        val obj get() = body as? JSONObject
        val arr get() = body as? JSONArray
        /** FastAPI error text. */
        val detail get() = obj?.opt("detail") as? String
    }

    /** [code] is the HTTP status, 0 when the server could not be reached; [detail] is the server's own text. */
    class ApiException(val code: Int, val detail: String? = null) : Exception(detail ?: "HTTP $code")

    interface TokenStore {
        val access: String
        val refresh: String
        fun save(access: String, refresh: String)
        fun clear()
    }

    private object PrefsTokens : TokenStore {
        override val access get() = Prefs.cabinetAccessToken
        override val refresh get() = Prefs.cabinetRefreshToken
        override fun save(access: String, refresh: String) = Prefs.saveCabinetTokens(access, refresh)
        override fun clear() {
            Prefs.saveCabinetTokens("", "")
            Prefs.cabinetPayment = ""
        }
    }

    // Replaced in unit tests.
    internal var tokens: TokenStore = PrefsTokens
    internal var http: (method: String, path: String, body: JSONObject?, token: String?, timeoutMs: Int) -> Response = ::send
    private val tokenLock = Any()

    val signedIn: Boolean get() = tokens.refresh.isNotEmpty()

    fun signOut() {
        val refresh = synchronized(tokenLock) { tokens.refresh.also { tokens.clear() } }
        if (refresh.isNotEmpty()) {
            runCatching { http("POST", "/auth/logout", JSONObject().put("refresh_token", refresh), null, TIMEOUT_MS) }
        }
    }

    // ---- sign-in -------------------------------------------------------

    data class DeepLink(val token: String, val url: String, val expiresInSec: Int) {
        /** The same link for the installed Telegram app; works where t.me is blocked. */
        val telegramUrl: String
            get() = url.replace(Regex("^https://t\\.me/([^?]+)\\?"), "tg://resolve?domain=$1&")
    }

    fun requestDeepLink(): DeepLink {
        val o = expect(anon("POST", "/auth/deeplink/start", JSONObject()))
        return DeepLink(o.getString("token"), o.getString("url"), o.optInt("expires_in", 600))
    }

    enum class PollState { PENDING, DONE, EXPIRED }

    fun pollDeepLink(token: String): PollState {
        val r = anon("POST", "/auth/deeplink/poll", JSONObject().put("token", token))
        if (r.code == 410) return PollState.EXPIRED
        val o = expect(r)
        if (o.text("status") != "ok") return PollState.PENDING
        saveTokens(o)
        return PollState.DONE
    }

    fun loginEmail(email: String, password: String) =
        saveTokens(expect(anon("POST", "/auth/email/login", JSONObject().put("email", email).put("password", password))))

    fun googleEnabled(): Boolean = expect(anon("GET", "/auth/config")).optBoolean("google")

    /** Google's sign-in page; the redirect comes back to [CABINET_URL]/auth/oauth/callback. */
    fun googleUrl(): String = expect(anon("GET", "/auth/google/url")).getString("url")

    fun googleCallback(code: String, state: String) =
        saveTokens(expect(anon("POST", "/auth/google/callback", JSONObject().put("code", code).put("state", state))))

    // ---- account data --------------------------------------------------

    /** Profile with `balance_kopeks`, `terms_accepted` and `subscription` (null when there is none). */
    fun me(): JSONObject = expect(authed("GET", "/me"))

    /** `{traffic: {used_bytes, …} | null, servers}` */
    fun overview(): JSONObject = expect(authed("GET", "/overview", timeoutMs = OVERVIEW_TIMEOUT_MS))

    /** `[{id, name, periods: [{days, price_kopeks, full_price_kopeks, discount_percent}]}]` */
    fun tariffs(): JSONArray = expectArr(authed("GET", "/tariffs"))

    /** `[{hwid, platform, model, os, app, last_seen}]` */
    fun devices(): JSONArray = expect(authed("GET", "/subscription/devices")).optJSONArray("devices") ?: JSONArray()

    fun deleteDevice(hwid: String) {
        expect(authed("DELETE", "/subscription/devices/" + URLEncoder.encode(hwid, "UTF-8").replace("+", "%20")))
    }

    /** Latest balance operations, newest first; charges are negative. */
    fun transactions(): JSONArray = expectArr(authed("GET", "/transactions"))

    fun acceptTerms() {
        expect(authed("POST", "/legal/accept", JSONObject()))
    }

    // ---- payments ------------------------------------------------------

    data class Payment(val id: Long, val url: String)

    enum class PaymentState { WAITING, PAID, FAILED }

    /** Payment opened in the browser and not finished yet; survives an app restart. */
    var pendingPayment: Payment?
        get() = runCatching { JSONObject(Prefs.cabinetPayment).let { Payment(it.getLong("id"), it.getString("url")) } }.getOrNull()
        set(value) {
            Prefs.cabinetPayment = value?.let { JSONObject().put("id", it.id).put("url", it.url).toString() } ?: ""
        }

    /** What is left to pay after the balance is used; the provider does not take less than 1 ₽. */
    fun amountDue(priceKopeks: Long, balanceKopeks: Long): Long =
        if (balanceKopeks >= priceKopeks) 0 else maxOf(priceKopeks - balanceKopeks, MIN_PAYMENT_KOPEKS)

    /**
     * Buys or renews. Null: paid from the balance. Otherwise the missing part
     * has to be paid; the server finishes the purchase once the money arrives.
     */
    fun buy(tariffId: Int, days: Int): Payment? {
        val o = expect(authed("POST", "/subscription/buy", JSONObject().put("tariff_id", tariffId).put("days", days), PAY_TIMEOUT_MS))
        return if (o.text("status") == "paid") null else payment(o)
    }

    fun topUp(amountKopeks: Long): Payment =
        payment(expect(authed("POST", "/balance/topup", JSONObject().put("amount_kopeks", amountKopeks), PAY_TIMEOUT_MS)))

    private fun payment(o: JSONObject): Payment {
        val url = o.text("payment_url")
        if (!url.startsWith("https://")) throw ApiException(502, "payment provider error")
        return Payment(o.getLong("payment_id"), url)
    }

    fun paymentState(id: Long): PaymentState {
        val o = expect(authed("GET", "/payments/$id"))
        return when {
            o.optBoolean("is_paid") -> PaymentState.PAID
            o.text("status") == "PENDING" -> PaymentState.WAITING
            else -> PaymentState.FAILED
        }
    }

    // ---- errors --------------------------------------------------------

    /** Plain-language message (string resource) for anything thrown here. */
    fun errorText(e: Throwable?): Int {
        if (e !is ApiException) return R.string.sub_error_generic
        return when (e.detail) {
            "wrong email or password" -> R.string.sub_err_credentials
            "invalid email" -> R.string.sub_err_email
            "user blocked" -> R.string.sub_err_blocked
            "google exchange failed", "no google id", "google disabled" -> R.string.sub_err_google
            "payment provider error", "payments disabled" -> R.string.sub_err_provider
            "amount too large" -> R.string.sub_topup_min
            "tariff/period not available", "tariff not found", "period not available" -> R.string.sub_err_tariff
            TERMS_NOT_ACCEPTED -> R.string.sub_terms_text
            else -> when {
                e.code == 0 -> R.string.sub_err_network
                e.code == 401 -> R.string.sub_err_session
                e.code >= 500 -> R.string.sub_err_server
                else -> R.string.sub_error_generic
            }
        }
    }

    // ---- plumbing ------------------------------------------------------

    private fun saveTokens(o: JSONObject) = synchronized(tokenLock) {
        tokens.save(o.getString("access_token"), o.getString("refresh_token"))
    }

    private fun expect(r: Response): JSONObject {
        if (!r.ok) throw ApiException(r.code, r.detail)
        return r.obj ?: JSONObject()
    }

    private fun expectArr(r: Response): JSONArray {
        if (!r.ok) throw ApiException(r.code, r.detail)
        return r.arr ?: JSONArray()
    }

    /**
     * Returns a working access token instead of [stale]. Refresh tokens are
     * one-time, so two parallel refreshes would sign the user out: callers
     * queue here and reuse the token the first of them has obtained.
     */
    private fun freshToken(stale: String): String = synchronized(tokenLock) {
        val current = tokens.access
        if (current.isNotEmpty() && current != stale) return current
        val refresh = tokens.refresh
        if (refresh.isEmpty()) throw ApiException(401)
        val r = http("POST", "/auth/refresh", JSONObject().put("refresh_token", refresh), null, TIMEOUT_MS)
        if (r.code == 401 || r.code == 403) tokens.clear() // rejected: the session is gone
        saveTokens(expect(r))
        return tokens.access
    }

    private fun anon(method: String, path: String, body: JSONObject? = null): Response = http(method, path, body, null, TIMEOUT_MS)

    private fun authed(method: String, path: String, body: JSONObject? = null, timeoutMs: Int = TIMEOUT_MS): Response {
        val token = tokens.access.ifEmpty { freshToken("") }
        val r = http(method, path, body, token, timeoutMs)
        return if (r.code == 401) http(method, path, body, freshToken(token), timeoutMs) else r
    }

    private fun send(method: String, path: String, body: JSONObject?, token: String?, timeoutMs: Int): Response {
        val conn = URL(BASE + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                // A fixed-length body is never re-sent behind our back: a purchase must not run twice.
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty().trim()
            val parsed: Any? = when {
                text.startsWith("{") -> runCatching { JSONObject(text) }.getOrNull()
                text.startsWith("[") -> runCatching { JSONArray(text) }.getOrNull()
                else -> null
            }
            return Response(code, parsed)
        } catch (_: IOException) {
            throw ApiException(0)
        } finally {
            conn.disconnect()
        }
    }
}
