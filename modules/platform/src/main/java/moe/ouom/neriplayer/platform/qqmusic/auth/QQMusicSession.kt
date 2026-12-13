package moe.ouom.neriplayer.platform.qqmusic.auth

// Credential renewal protocol adapted from HGODLK/MusicOne, GPL-3.0-or-later.

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.ouom.neriplayer.network.http.awaitResponse
import moe.ouom.neriplayer.platform.qqmusic.api.*
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Keep renewal fields from login JSON, which are not necessarily Set-Cookie headers. */
internal fun qqSessionCookie(
    data: JSONObject,
    base: String = "",
    expectedAccount: String? = null,
    loginMethod: Int? = null,
    refreshedAt: Long? = null
): String {
    val id = listOf("musicid", "str_musicid", "musicId", "userid", "user_id", "uin")
        .firstNotNullOfOrNull { name -> data.optString(name).removePrefix("o").trimStart('0')
            .takeIf { it.isNotEmpty() && it.all(Char::isDigit) } }
        ?: expectedAccount ?: throw QQMusicException(QQMusicException.Kind.REQUEST_FAILED)
    if (expectedAccount != null && id != expectedAccount)
        throw QQMusicException(QQMusicException.Kind.REQUEST_FAILED)
    val key = listOf("musickey", "music_key", "qqmusic_key", "qm_keyst", "strMusicKey")
        .firstNotNullOfOrNull { data.optString(it).takeIf { v -> v.isNotBlank() && v != "null" } }
        ?: throw QQMusicException(QQMusicException.Kind.REQUEST_FAILED)
    val values = parseQQCookies(base).toMutableMap()
    listOf("openid", "refresh_token", "access_token", "expired_at", "unionid", "refresh_key",
        "musickeyCreateTime", "keyExpiresIn", "needRefreshKeyIn", "loginType").forEach { name ->
        if (data.has(name) && !data.isNull(name)) values[name] = data.get(name).toString()
    }
    values.putAll(mapOf("musicid" to id, "str_musicid" to id, "qqmusic_uin" to id,
        "uin" to "o${id.padStart(10, '0')}", "musickey" to key, "qqmusic_key" to key,
        "qm_keyst" to key, "authst" to key))
    if (expectedAccount != null && key != qqMusicKey(base) &&
        (!data.has("musickeyCreateTime") || !data.has("keyExpiresIn"))) {
        // A new key must not inherit the old key's expiry when the server omits new timing.
        values.remove("musickeyCreateTime")
        values.remove("keyExpiresIn")
    }
    if (key != qqMusicKey(base) && !data.has("needRefreshKeyIn")) values.remove("needRefreshKeyIn")
    if (loginMethod != null) values["tmeLoginMethod"] = loginMethod.toString()
    if (refreshedAt != null) {
        values["qq_refreshed_at"] = refreshedAt.toString()
        if ((data.optLong("musickeyCreateTime") <= 0 || "musickeyCreateTime" !in values) &&
            (values["keyExpiresIn"]?.toLongOrNull() ?: 0) > 0) {
            values["musickeyCreateTime"] = refreshedAt.toString()
        }
    }
    // Never allow JSON credential values to introduce additional cookie fields or headers.
    if (values.values.any { value -> value.any { it == ';' || it == '\r' || it == '\n' } })
        throw QQMusicException(QQMusicException.Kind.REQUEST_FAILED)
    return values.entries.joinToString("; ") { "${it.key}=${it.value}" }
}

internal fun qqSessionNeedsRefresh(cookie: String, nowSeconds: Long): Boolean {
    val values = parseQQCookies(cookie)
    val created = values["musickeyCreateTime"]?.toLongOrNull()?.takeIf { it in 1..nowSeconds }
    val lifetime = values["keyExpiresIn"]?.toLongOrNull()?.takeIf { it > 0 }
    val elapsed = created?.let { nowSeconds - it }
    if (elapsed != null && lifetime != null && elapsed >= lifetime - minOf(600L, lifetime / 10)) return true
    val hint = values["needRefreshKeyIn"]?.toLongOrNull()?.takeIf { it > 0 }
    val refreshed = values["qq_refreshed_at"]?.toLongOrNull()?.takeIf { it in 1..nowSeconds }
    val hintAnchor = created ?: refreshed
    if (hintAnchor != null && hint != null && nowSeconds - hintAnchor >= hint) return true
    return values["tmeLoginMethod"] == "3" && refreshed != null && nowSeconds - refreshed >= 6 * 3600L
}

/** Serializes renewal and never restores credentials replaced by logout or another login. */
internal class QQMusicSession(
    private val read: suspend () -> String,
    private val replace: suspend (String, String) -> Boolean,
    private val renew: suspend (String) -> String,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val mutex = Mutex()
    private var lastAttemptAt: Long? = null
    private var lastAttemptAccount: String? = null
    private var lastAttemptCookie: String? = null
    private var lastFailure: QQMusicException? = null

    suspend fun cookie(rejectedCookie: String? = null): String = mutex.withLock {
        val current = read()
        if (current.isBlank() || (rejectedCookie != null && current != rejectedCookie)) return@withLock current
        val time = now()
        if (rejectedCookie == null && !qqSessionNeedsRefresh(current, time / 1000)) return@withLock current
        val account = qqAccountId(current)
        val previous = lastAttemptAt
        if (lastAttemptAccount == account && previous != null && time >= previous && time - previous < 300_000L) {
            if (rejectedCookie != null && current == lastAttemptCookie) lastFailure?.let { throw it }
            return@withLock current
        }
        lastAttemptAccount = account
        lastAttemptCookie = current
        lastAttemptAt = time
        lastFailure = null
        try {
            val updated = renew(current)
            if (updated != current) replace(current, updated)
        } catch (cancelled: CancellationException) {
            lastAttemptAt = null
            throw cancelled
        }
        catch (error: Exception) {
            // A failed renewal must not erase a possibly usable session or prevent offline use.
            if (read() == current && error is QQMusicException && error.kind in
                setOf(QQMusicException.Kind.LOGIN_REQUIRED, QQMusicException.Kind.VERIFICATION_REQUIRED)) {
                lastFailure = error
                if (rejectedCookie != null) throw error
            }
        }
        read()
    }
}

internal class QQMusicSessionClient(client: OkHttpClient) {
    private val http = client.newBuilder().cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false).followSslRedirects(false)
        .callTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build()

    suspend fun sendSms(phone: String, areaCode: String, deviceId: String): QQMusicSmsChallenge {
        require(phone.length in 6..20 && phone.all { it in '0'..'9' })
        require(areaCode.length in 1..4 && areaCode.all { it in '0'..'9' })
        val (_, cookie) = request(
            "SendPhoneAuthCode",
            JSONObject().put("tmeAppid", "qqmusic").put("areaCode", areaCode).put("phoneNo", phone),
            androidComm(deviceId), ""
        )
        return QQMusicSmsChallenge(phone, cookie)
    }

    suspend fun signInWithSms(challenge: QQMusicSmsChallenge, code: String, deviceId: String): String {
        require(code.length in 4..10 && code.all { it in '0'..'9' })
        val (data, cookie) = request(
            "Login",
            JSONObject().put("phoneNo", challenge.phone).put("code", code).put("loginMode", 1),
            androidComm(deviceId).put("tmeLoginType", 0), challenge.cookie
        )
        return qqSessionCookie(data, cookie, loginMethod = 3, refreshedAt = nowSeconds())
    }

    suspend fun renew(cookie: String, deviceId: String): String {
        val account = qqAccountId(cookie)
        val key = qqMusicKey(cookie)
        if (account.isBlank() || key.isBlank())
            throw QQMusicException(QQMusicException.Kind.LOGIN_REQUIRED)
        val values = parseQQCookies(cookie)
        val loginType = qqLoginType(cookie)
        val loginMethod = values["tmeLoginMethod"]?.toIntOrNull()?.takeIf { it in 1..3 } ?: loginType
        val param = JSONObject().put("openid", values["openid"].orEmpty())
            .put("refresh_token", values["refresh_token"].orEmpty())
            .put("musickey", key).put("refresh_key", values["refresh_key"].orEmpty()).put("loginMode", 2)
        val comm = androidComm(deviceId).put("tmeLoginType", loginType)
            .put("tmeLoginMethod", loginMethod).put("qq", account).put("authst", key)
        if (loginType == 2) {
            param.put("access_token", values["access_token"].orEmpty())
                .put("expired_in", values["expired_at"]?.toLongOrNull() ?: 0L)
            values["access_token"]?.takeIf(String::isNotBlank)?.let { comm.put("psrf_qqaccess_token", it) }
            values["openid"]?.takeIf(String::isNotBlank)?.let { comm.put("psrf_qqopenid", it) }
            values["expired_at"]?.takeIf(String::isNotBlank)?.let { comm.put("psrf_access_token_expiresAt", it) }
        } else {
            param.put("str_musicid", account).put("unionid", values["unionid"].orEmpty())
            values["openid"]?.takeIf(String::isNotBlank)?.let { comm.put("wxopenid", it) }
            values["refresh_token"]?.takeIf(String::isNotBlank)?.let { comm.put("wxrefresh_token", it) }
        }
        if (loginType == 2 || loginMethod == 3) param.put("musicid", account.toLongOrNull() ?: 0L)
        val (data, received) = request("Login", param, comm, cookie)
        if (data.optInt("loginType") !in 1..2) data.put("loginType", loginType)
        return qqSessionCookie(data, received, account, loginMethod, nowSeconds())
    }

    private fun qqLoginType(cookie: String): Int =
        parseQQCookies(cookie)["loginType"]?.toIntOrNull()?.takeIf { it in 1..2 }
            ?: if (qqMusicKey(cookie).startsWith("W_X")) 1 else 2

    private fun nowSeconds() = System.currentTimeMillis() / 1000

    private fun androidComm(deviceId: String) = JSONObject()
        .put("ct", 11).put("cv", 14090008).put("v", 14090008).put("chid", "10003505")
        .put("tmeAppID", "qqmusic").put("tmeLoginMethod", 3).put("QIMEI", "").put("QIMEI36", "")
        .put("OpenUDID", deviceId).put("OpenUDID2", deviceId).put("udid", deviceId).put("aid", deviceId)
        .put("os_ver", "14").put("phonetype", "NeriPlayer").put("rom", "NeriPlayer")
        .put("devicelevel", "34").put("newdevicelevel", "34")

    private fun requireLoginSuccess(result: JSONObject) {
        val code = result.optInt("code", -1)
        if (code == 104400 || code == 104401)
            throw QQMusicException(QQMusicException.Kind.LOGIN_REQUIRED, code.toString())
        requireQQSuccess(result)
    }

    private suspend fun request(
        method: String, param: JSONObject, comm: JSONObject, cookie: String
    ): Pair<JSONObject, String> {
        val body = JSONObject().put("comm", comm).put("phoneLogin", JSONObject()
            .put("module", "music.login.LoginServer").put("method", method).put("param", param))
        val request = Request.Builder().url("https://u.y.qq.com/cgi-bin/musicu.fcg")
            .apply { if (cookie.isNotBlank()) header("Cookie", cookie) }
            .header("Referer", "https://y.qq.com/")
            .header("User-Agent", "QQMusic 14090008(android 14)")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return http.newCall(request).awaitResponse { response ->
            if (!response.isSuccessful) throw QQMusicException(QQMusicException.Kind.REQUEST_FAILED)
            val root = JSONObject(response.body.string())
            requireLoginSuccess(root)
            val result = root.optJSONObject("phoneLogin") ?: throw QQMusicException(QQMusicException.Kind.REQUEST_FAILED)
            val data = result.optJSONObject("data") ?: JSONObject()
            requireLoginSuccess(result)
            val cookies = parseQQCookies(cookie).toMutableMap()
            Cookie.parseAll(response.request.url, response.headers).forEach {
                if (it.expiresAt > System.currentTimeMillis() && it.value.isNotEmpty()) cookies[it.name] = it.value
                else cookies.remove(it.name)
            }
            data to cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }
    }
}

class QQMusicSmsChallenge internal constructor(
    internal val phone: String,
    internal val cookie: String
)
