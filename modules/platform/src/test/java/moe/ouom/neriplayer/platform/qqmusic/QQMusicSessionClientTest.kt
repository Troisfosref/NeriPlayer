package moe.ouom.neriplayer.platform.qqmusic

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import moe.ouom.neriplayer.platform.qqmusic.api.*
import moe.ouom.neriplayer.platform.qqmusic.auth.QQMusicSessionClient
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QQMusicSessionClientTest {
    @Before fun initializeAndroidHttp() { OkHttp.initialize(ApplicationProvider.getApplicationContext()) }

    @Test fun `renewal sends saved refresh fields with the matching identity and updates all key aliases`() = runBlocking {
        val old = "musicid=123; musickey=old; refresh_key=renew; openid=open; loginType=2"
        var calls = 0
        val client = QQMusicSessionClient(OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            assertEquals("u.y.qq.com",chain.request().url.host)
            assertEquals(old,chain.request().header("Cookie"))
            val buffer = Buffer(); requireNotNull(chain.request().body).writeTo(buffer)
            val body = JSONObject(buffer.readUtf8())
            assertEquals("stable-device",body.getJSONObject("comm").getString("OpenUDID"))
            assertEquals(2,body.getJSONObject("comm").getInt("tmeLoginType"))
            val request = body.getJSONObject("phoneLogin")
            assertEquals("music.login.LoginServer",request.getString("module"))
            assertEquals("Login",request.getString("method"))
            val param = request.getJSONObject("param")
            assertEquals(2,param.getInt("loginMode"))
            assertEquals("renew",param.getString("refresh_key"))
            assertEquals(123L, param.getLong("musicid"))
            assertFalse(param.has("str_musicid"))
            assertEquals(2, body.getJSONObject("comm").getInt("tmeLoginMethod"))
            assertEquals("open", body.getJSONObject("comm").getString("psrf_qqopenid"))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"code":0,"phoneLogin":{"code":0,"data":{"musicid":123,"musickey":"fresh",
                    "refresh_key":"renew-next","musickeyCreateTime":1000,"keyExpiresIn":7200}}}""".toResponseBody()).build()
        }.build())
        val result = client.renew(old,"stable-device")
        assertEquals("fresh",qqMusicKey(result))
        assertEquals("renew-next",parseQQCookies(result)["refresh_key"])
        assertEquals("7200",parseQQCookies(result)["keyExpiresIn"])
        assertEquals(1,calls)
    }

    @Test fun `SMS keeps its own challenge cookie and renews with the same device and login method`() = runBlocking {
        var calls = 0
        val client = QQMusicSessionClient(OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            val request = chain.request()
            val buffer = Buffer()
            requireNotNull(request.body).writeTo(buffer)
            val body = JSONObject(buffer.readUtf8())
            val comm = body.getJSONObject("comm")
            assertEquals("stable-device", comm.getString("OpenUDID"))
            assertEquals(3, comm.getInt("tmeLoginMethod"))
            val login = body.getJSONObject("phoneLogin")
            val param = login.getJSONObject("param")
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            val data = when (calls) {
                1 -> {
                    assertEquals("SendPhoneAuthCode", login.getString("method"))
                    assertEquals("86", param.getString("areaCode"))
                    assertNull(request.header("Cookie"))
                    response.addHeader("Set-Cookie", "sms_session=fixture; Secure; Path=/")
                    "{}"
                }
                2 -> {
                    assertEquals("Login", login.getString("method"))
                    assertEquals(1, param.getInt("loginMode"))
                    assertEquals("13800000000", param.getString("phoneNo"))
                    assertEquals("123456", param.getString("code"))
                    assertEquals("sms_session=fixture", request.header("Cookie"))
                    """{"musicid":123,"musickey":"fresh","loginType":2,"refresh_key":"renew","needRefreshKeyIn":1800}"""
                }
                3 -> {
                    assertEquals(2, param.getInt("loginMode"))
                    assertEquals("renew", param.getString("refresh_key"))
                    assertEquals("fresh", comm.getString("authst"))
                    """{"musicid":123,"musickey":"renewed"}"""
                }
                else -> error("Unexpected request")
            }
            response.body("""{"code":0,"phoneLogin":{"code":0,"data":$data}}""".toResponseBody()).build()
        }.build())
        val challenge = client.sendSms("13800000000", "86", "stable-device")
        val cookie = client.signInWithSms(challenge, "123456", "stable-device")
        val fields = parseQQCookies(cookie)
        assertEquals("3", fields["tmeLoginMethod"])
        assertEquals("renew", fields["refresh_key"])
        assertFalse(cookie.contains("123456"))
        assertFalse(cookie.contains("13800000000"))
        val updated = client.renew(cookie, "stable-device")
        assertEquals("renewed", qqMusicKey(updated))
        assertEquals("3", parseQQCookies(updated)["tmeLoginMethod"])
        assertEquals(3, calls)
    }
}
