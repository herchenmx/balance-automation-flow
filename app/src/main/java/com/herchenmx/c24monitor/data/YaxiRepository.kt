package com.herchenmx.c24monitor.data

import android.content.Context
import android.util.Base64
import android.util.Log
import com.herchenmx.c24monitor.BuildConfig
import com.herchenmx.c24monitor.crypto.YaxiCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class YaxiAuthException(val httpCode: Int) : Exception("YAXI API auth error: HTTP $httpCode")
class BankSessionException(message: String) : Exception(message)
class YaxiException(message: String) : Exception(message)

class YaxiRepository(private val context: Context) {

    companion object {
        private const val TAG = "YaxiRepository"
        private const val BASE_URL = "https://api.yaxi.tech/"
        private const val SETTLEMENT_URL = "https://api.yaxi.tech/key-settlement"
        private const val BALANCES_URL = "https://api.yaxi.tech/balances/service"
        private const val CONFIRMATION_URL = "https://api.yaxi.tech/balances/confirmation"
        const val CONNECTION_ID = "connection-72724840-0312-4953-980c-2bc0a8efce97"
        private const val CLIENT_VERSION = "0.7.0"
        private const val MEDIA_TYPE = "application/vnd.yaxi.v5"
        private const val TICKET_TTL_SECONDS = 14L * 60 // 14 minutes (YAXI max is 15 min)
        private const val SETTLEMENT_TTL_MS = 23L * 60 * 60 * 1000 // 23 hours
        private const val REDIRECT_URI = "c24monitor://auth/callback"
    }

    private val prefs = AppPreferences(context)
    private val keyId = BuildConfig.YAXI_KEY_ID
    private val keySecretB64 = BuildConfig.YAXI_KEY_SECRET

    /**
     * Fetch current C24 balance.
     * Returns (balanceAmount, updatedConnectionDataB64_or_null).
     */
    suspend fun fetchBalance(connectionDataB64: String): Pair<String, String?> {
        val (ticket, ticketId) = getOrCreateTicket()
        val session = getOrCreateSettlement(ticket, ticketId)

        val bodyJson = JSONObject().apply {
            put("connectionData", connectionDataB64)
            put("session", JSONObject.NULL)
        }.toString()

        val responseJson = sealedPost(BALANCES_URL, ticketId, ticket, bodyJson, session)
        return parseBalanceResponse(responseJson)
    }

    /**
     * Start C24 PSD2 auth. Returns the URL to open in a browser/Custom Tab.
     * Saves the YAXI Redirect context to DataStore for use in completeAuth().
     */
    suspend fun initiateAuth(): String {
        val (ticket, ticketId) = getOrCreateTicket()
        val session = getOrCreateSettlement(ticket, ticketId)

        val bodyJson = JSONObject().apply {
            put("credentials", JSONObject().apply {
                put("connectionId", CONNECTION_ID)
                put("userId", JSONObject.NULL)
                put("password", JSONObject.NULL)
                put("connectionData", JSONObject.NULL)
            })
            put("session", JSONObject.NULL)
            put("recurringConsents", false)
        }.toString()

        val responseJson = sealedPost(
            url = BALANCES_URL,
            ticketId = ticketId,
            ticket = ticket,
            bodyJson = bodyJson,
            session = session,
            redirectUri = REDIRECT_URI,
        )

        return when {
            responseJson.has("Redirect") -> {
                val redirect = responseJson.getJSONObject("Redirect")
                val contextB64 = redirect.getString("context") // already base64
                prefs.set(AppPreferences.Keys.AUTH_CONTEXT_B64, contextB64)
                redirect.getString("url")
            }
            responseJson.has("Result") -> {
                // Already have an active session — unlikely without connectionData but handle it
                val result = responseJson.getJSONArray("Result")
                if (!result.isNull(2)) {
                    prefs.set(AppPreferences.Keys.CONNECTION_DATA_B64, result.getString(2))
                }
                "" // empty = already authed
            }
            else -> {
                Log.w(TAG, "Unexpected auth response: ${responseJson.toString().take(200)}")
                throw YaxiException("Unexpected auth response type")
            }
        }
    }

    /**
     * Complete C24 PSD2 auth after the user approves in the C24 app.
     * Uses the saved Redirect context to call the confirmation endpoint.
     * Saves connectionData on success.
     */
    suspend fun completeAuth() {
        val contextB64 = prefs.get(AppPreferences.Keys.AUTH_CONTEXT_B64)
            ?: throw YaxiException("No pending auth context — call initiateAuth() first")

        val (ticket, ticketId) = getOrCreateTicket()
        val session = getOrCreateSettlement(ticket, ticketId)

        val bodyJson = JSONObject().apply {
            put("context", contextB64)
        }.toString()

        val responseJson = sealedPost(CONFIRMATION_URL, ticketId, ticket, bodyJson, session)

        if (responseJson.has("Result")) {
            val result = responseJson.getJSONArray("Result")
            if (!result.isNull(2)) {
                prefs.set(AppPreferences.Keys.CONNECTION_DATA_B64, result.getString(2))
                prefs.clear(AppPreferences.Keys.AUTH_CONTEXT_B64)
                Log.i(TAG, "C24 auth complete, connectionData saved")
            } else {
                throw YaxiException("Auth confirmation returned Result but no connectionData")
            }
        } else {
            Log.w(TAG, "Auth confirmation response: ${responseJson.toString().take(200)}")
            throw YaxiException("Auth confirmation failed — unexpected response")
        }
    }

    // ── Ticket management ────────────────────────────────────────────────────

    private suspend fun getOrCreateTicket(): Pair<String, String> {
        val existingJwt = prefs.get(AppPreferences.Keys.TICKET_JWT)
        val existingId = prefs.get(AppPreferences.Keys.TICKET_ID)
        val expiry = prefs.get(AppPreferences.Keys.TICKET_EXPIRY_SEC) ?: 0L
        val nowSec = System.currentTimeMillis() / 1000

        if (existingJwt != null && existingId != null && expiry > nowSec + 60) {
            return Pair(existingJwt, existingId)
        }

        return createNewTicket()
    }

    private suspend fun createNewTicket(): Pair<String, String> {
        val ticketId = UUID.randomUUID().toString()
        val expiry = System.currentTimeMillis() / 1000 + TICKET_TTL_SECONDS

        val header = JSONObject().apply {
            put("alg", "HS256")
            put("typ", "JWT")
            put("kid", keyId)
        }
        val payload = JSONObject().apply {
            put("exp", expiry)
            put("data", JSONObject().apply {
                put("service", "Balances")
                put("id", ticketId)
                put("data", JSONObject.NULL)
            })
        }

        val headerB64 = b64url(header.toString().toByteArray())
        val payloadB64 = b64url(payload.toString().toByteArray())
        val signingInput = "$headerB64.$payloadB64"

        val keyBytes = Base64.decode(keySecretB64, Base64.DEFAULT)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        val sig = mac.doFinal(signingInput.toByteArray())
        val jwt = "$signingInput.${b64url(sig)}"

        prefs.set(AppPreferences.Keys.TICKET_JWT, jwt)
        prefs.set(AppPreferences.Keys.TICKET_ID, ticketId)
        prefs.set(AppPreferences.Keys.TICKET_EXPIRY_SEC, expiry)

        Log.d(TAG, "Created new YAXI ticket (id=$ticketId, exp=$expiry)")
        return Pair(jwt, ticketId)
    }

    // ── Settlement management ─────────────────────────────────────────────────

    private data class Session(
        val clientKeyPair: YaxiCrypto.KeyPair,
        val serverPublicKey: ByteArray,
        val sessionIdB64: String,
    )

    private suspend fun getOrCreateSettlement(ticket: String, ticketId: String): Session {
        val createdAt = prefs.get(AppPreferences.Keys.SETTLEMENT_CREATED_AT_MS) ?: 0L
        val clientPrivB64 = prefs.get(AppPreferences.Keys.CLIENT_PRIVATE_KEY_B64)
        val clientPubB64 = prefs.get(AppPreferences.Keys.CLIENT_PUBLIC_KEY_B64)
        val serverPubB64 = prefs.get(AppPreferences.Keys.SERVER_PUBLIC_KEY_B64)
        val sessionIdB64 = prefs.get(AppPreferences.Keys.SESSION_ID_B64)
        val nowMs = System.currentTimeMillis()

        if (clientPrivB64 != null && clientPubB64 != null
            && serverPubB64 != null && sessionIdB64 != null
            && nowMs - createdAt < SETTLEMENT_TTL_MS
        ) {
            return Session(
                clientKeyPair = YaxiCrypto.KeyPair(
                    privateKey = Base64.decode(clientPrivB64, Base64.DEFAULT),
                    publicKey = Base64.decode(clientPubB64, Base64.DEFAULT),
                ),
                serverPublicKey = Base64.decode(serverPubB64, Base64.DEFAULT),
                sessionIdB64 = sessionIdB64,
            )
        }

        return performSettlement(ticketId)
    }

    private suspend fun performSettlement(ticketId: String): Session = withContext(Dispatchers.IO) {
        val clientKeyPair = YaxiCrypto.generateKeyPair()
        val clientPubB64 = Base64.encodeToString(clientKeyPair.publicKey, Base64.NO_WRAP)

        Log.d(TAG, "Starting key settlement for ticket $ticketId")

        val conn = URL(SETTLEMENT_URL).openConnection() as HttpURLConnection
        try {
            conn.apply {
                requestMethod = "POST"
                setRequestProperty("yaxi-ticket-id", ticketId)
                setRequestProperty("accept", MEDIA_TYPE)
                setRequestProperty("content-type", "application/json")
                connectTimeout = 30_000
                readTimeout = 30_000
                doOutput = true
                doInput = true
            }
            conn.outputStream.use { it.write(JSONObject().put("publicKey", clientPubB64).toString().toByteArray()) }

            val code = conn.responseCode
            if (code == 401 || code == 403) throw YaxiAuthException(code)
            if (code !in 200..299) throw YaxiException("Settlement HTTP $code")

            val responseText = conn.inputStream.bufferedReader().readText()
            val responseJson = JSONObject(responseText)

            // Decrypt the settlement box to get server's session public key
            val chachaBoxBytes = Base64.decode(responseJson.getString("chachaBox"), Base64.DEFAULT)
            val boxPlaintext = YaxiCrypto.unseal(clientKeyPair, chachaBoxBytes)
            val boxJson = JSONObject(String(boxPlaintext, Charsets.UTF_8))

            val serverPubB64 = boxJson.getString("publicKey")
            val sessionIdB64 = boxJson.getString("sessionId")
            val serverPublicKey = Base64.decode(serverPubB64, Base64.DEFAULT)

            // Cache settlement state
            prefs.set(AppPreferences.Keys.SETTLEMENT_CREATED_AT_MS, System.currentTimeMillis())
            prefs.set(AppPreferences.Keys.CLIENT_PRIVATE_KEY_B64, Base64.encodeToString(clientKeyPair.privateKey, Base64.NO_WRAP))
            prefs.set(AppPreferences.Keys.CLIENT_PUBLIC_KEY_B64, clientPubB64)
            prefs.set(AppPreferences.Keys.SERVER_PUBLIC_KEY_B64, serverPubB64)
            prefs.set(AppPreferences.Keys.SESSION_ID_B64, sessionIdB64)

            Log.d(TAG, "Settlement complete")
            Session(clientKeyPair, serverPublicKey, sessionIdB64)
        } finally {
            conn.disconnect()
        }
    }

    // ── Sealed HTTP POST ───────────────────────────────────────────────────────

    private suspend fun sealedPost(
        url: String,
        ticketId: String,
        ticket: String,
        bodyJson: String,
        session: Session,
        redirectUri: String? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val sealedTicket = YaxiCrypto.seal(session.serverPublicKey, ticket.toByteArray(Charsets.UTF_8))
        val sealedTicketB64 = Base64.encodeToString(sealedTicket, Base64.NO_WRAP)
        val sealedBody = YaxiCrypto.seal(session.serverPublicKey, bodyJson.toByteArray(Charsets.UTF_8))

        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.apply {
                requestMethod = "POST"
                setRequestProperty("yaxi-ticket-id", ticketId)
                setRequestProperty("accept", MEDIA_TYPE)
                setRequestProperty("yaxi-client-version", CLIENT_VERSION)
                setRequestProperty("yaxi-ticket", sealedTicketB64)
                setRequestProperty("yaxi-session-id", session.sessionIdB64)
                setRequestProperty("content-type", "application/json")
                if (redirectUri != null) setRequestProperty("yaxi-redirect-uri", redirectUri)
                connectTimeout = 30_000
                readTimeout = 30_000
                doOutput = true
                doInput = true
            }
            conn.outputStream.use { it.write(sealedBody) }

            val code = conn.responseCode
            if (code == 401 || code == 403) throw YaxiAuthException(code)
            if (code !in 200..299) throw YaxiException("API HTTP $code")

            val responseBytes = conn.inputStream.readBytes()
            val plaintext = YaxiCrypto.unseal(session.clientKeyPair, responseBytes)
            val responseText = String(plaintext, Charsets.UTF_8)
            Log.d(TAG, "Response (truncated): ${responseText.take(200)}")
            JSONObject(responseText)
        } finally {
            conn.disconnect()
        }
    }

    // ── Response parsing ───────────────────────────────────────────────────────

    private fun parseBalanceResponse(json: JSONObject): Pair<String, String?> {
        when {
            json.has("Result") -> {
                val result = json.getJSONArray("Result")
                val jwt = result.getString(0)
                val updatedConnectionData = if (!result.isNull(2)) result.getString(2) else null
                val balance = extractBalanceFromJwt(jwt)
                return Pair(balance, updatedConnectionData)
            }
            json.has("Redirect") -> throw BankSessionException("C24 session expired — re-authentication required")
            json.has("Dialog") -> throw BankSessionException("C24 requires interaction")
            else -> throw YaxiException("Unknown response: ${json.toString().take(100)}")
        }
    }

    private fun extractBalanceFromJwt(jwt: String): String {
        val parts = jwt.split(".")
        require(parts.size >= 2) { "Invalid JWT structure" }

        val paddedPayload = parts[1].let { it + "=".repeat((4 - it.length % 4) % 4) }
        val payloadBytes = Base64.decode(paddedPayload, Base64.URL_SAFE or Base64.NO_WRAP)
        val payloadJson = JSONObject(String(payloadBytes, Charsets.UTF_8))
        Log.d(TAG, "JWT payload: ${payloadJson.toString().take(500)}")

        val data = payloadJson.optJSONObject("data")
            ?: throw YaxiException("JWT has no 'data' field")

        // Berlin Group PSD2 format: data.balances[n].balances[m].balanceAmount.amount
        val accounts = data.optJSONArray("balances")
            ?: throw YaxiException("JWT data has no 'balances' field — check logcat for JWT structure")

        for (i in 0 until accounts.length()) {
            val account = accounts.getJSONObject(i)
            val balances = account.optJSONArray("balances") ?: continue

            // Prefer closingBooked (end-of-day confirmed balance)
            for (j in 0 until balances.length()) {
                val b = balances.getJSONObject(j)
                if (b.optString("balanceType") == "closingBooked") {
                    return b.getJSONObject("balanceAmount").getString("amount")
                }
            }
            // Fallback to any first balance
            if (balances.length() > 0) {
                val b = balances.getJSONObject(0)
                val amt = b.optJSONObject("balanceAmount")
                if (amt != null) return amt.getString("amount")
            }
        }

        throw YaxiException("Could not find balance amount in JWT — check logcat for JWT payload")
    }

    // ── Utilities ──────────────────────────────────────────────────────────────

    private fun b64url(data: ByteArray): String =
        Base64.encodeToString(data, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
}
