package com.example.unimarket.data.remote

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.unimarket.data.local.UserPreferences
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class SupabaseSessionTokensTest {
    private lateinit var prefs: UserPreferences
    private val url = "https://example.invalid"
    private val headers = mutableListOf<String?>()
    private var refreshCount = 0

    @Before fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        prefs = UserPreferences(object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) =
                baseContext.getSharedPreferences("auth_test_$name", mode)
        })
        prefs.saveAuthenticatedSession(1, "user-a", "access-a", "refresh-a")
    }

    @After fun clear() = prefs.clearSession()

    private fun response(request: Request, code: Int, body: String) =
        Response.Builder().request(request).code(code).message("Test").protocol(Protocol.HTTP_1_1)
            .body(body.toResponseBody("application/json".toMediaType())).build()

    private fun perform(beforeRefreshResponse: () -> Unit = {}): Int {
        val auth = OkHttpClient.Builder().addInterceptor { chain ->
            refreshCount++
            beforeRefreshResponse()
            response(chain.request(), 200, """{"access_token":"fresh-a","refresh_token":"rotated-a"}""")
        }.build()
        val sessions = SupabaseSessionTokens(prefs, url, "publishable", auth)
        val api = OkHttpClient.Builder()
            .addInterceptor(SupabaseApi.sessionInterceptor("publishable", sessions))
            .addInterceptor { chain ->
                val bearer = chain.request().header("Authorization")
                headers += bearer
                response(chain.request(), if (bearer == "Bearer fresh-a") 200 else 401, "{}")
            }.build()
        return api.newCall(Request.Builder().url("$url/rest/v1/messages").build()).execute().use { it.code }
    }

    @Test fun unauthorizedResponseRotatesOnceAndRetriesAsSameUser() {
        assertEquals(200, perform())
        assertEquals(listOf("Bearer access-a", "Bearer fresh-a"), headers)
        assertEquals(1, refreshCount)
        assertEquals("rotated-a", prefs.getRefreshToken())
    }

    @Test fun logoutDuringRefreshDiscardsResponse() {
        assertTrue(runCatching { perform { prefs.clearSession() } }.exceptionOrNull() is IOException)
        assertEquals(listOf("Bearer access-a"), headers)
        assertNull(prefs.getAccessToken())
        assertNull(prefs.getRefreshToken())
    }

    @Test fun switchDuringRefreshPreservesNewAccountAndDoesNotReplay() {
        assertTrue(runCatching {
            perform { prefs.saveAuthenticatedSession(2, "user-b", "access-b", "refresh-b") }
        }.exceptionOrNull() is IOException)
        assertEquals(listOf("Bearer access-a"), headers)
        assertEquals("user-b", prefs.getUserUuid())
        assertEquals("refresh-b", prefs.getRefreshToken())
    }
}
