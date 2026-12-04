package com.herchenmx.c24monitor.data

import android.content.Context
import android.util.Log
import com.herchenmx.c24monitor.BuildConfig
import kotlinx.serialization.json.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tech.yaxi.routex.client.RoutexClient
import tech.yaxi.routex.models.AccountReference
import tech.yaxi.routex.models.BalanceType
import tech.yaxi.routex.models.BalancesResult
import tech.yaxi.routex.models.ConfirmationContext
import tech.yaxi.routex.models.ConnectionData
import tech.yaxi.routex.models.ConnectionId
import tech.yaxi.routex.models.Credentials
import tech.yaxi.routex.models.Response
import tech.yaxi.routex.tickets.RoutexTicketIssuer

class YaxiAuthException(val httpCode: Int) : Exception("YAXI API auth error: HTTP $httpCode")
class BankSessionException(message: String) : Exception(message)
class YaxiException(message: String) : Exception(message)

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
class YaxiRepository(private val context: Context) {

    companion object {
        private const val TAG = "YaxiRepository"
        const val CONNECTION_ID = "connection-72724840-0312-4953-980c-2bc0a8efce97"
        private const val USER_ID = "primary"
        private const val REDIRECT_URI = "c24monitor://auth/callback"
    }

    private val prefs = AppPreferences(context)
    private val client = RoutexClient()
    private val ticketIssuer = RoutexTicketIssuer(
        apiKeyId = BuildConfig.YAXI_KEY_ID,
        base64Secret = BuildConfig.YAXI_KEY_SECRET,
    )

    suspend fun fetchBalance(connectionDataJson: String, iban: String): Pair<String, String?> =
        withContext(Dispatchers.IO) {
            val connectionData = ConnectionData.fromJson(connectionDataJson)
            val ticket = ticketIssuer.balances()
            val accounts = listOf(AccountReference.iban(iban))

            val response = client.balances(ticket, connectionData, accounts)

            when (response) {
                is Response.Result -> {
                    val balancesResult = response.authenticated.decodeUnverified()
                    val balance = extractBalanceString(balancesResult)
                    val newBase64 = response.connectionData?.toJson()
                    Pair(balance, newBase64)
                }
                is Response.Redirect -> throw BankSessionException("C24 session expired — re-authentication required")
                is Response.RedirectHandle -> throw BankSessionException("C24 session expired — re-authentication required")
                is Response.Dialog -> throw BankSessionException("C24 requires interaction")
            }
        }

    suspend fun initiateAuth(iban: String): String = withContext(Dispatchers.IO) {
        val ticket = ticketIssuer.balances()
        val credentials = Credentials(connectionId = ConnectionId(CONNECTION_ID), userId = USER_ID)
        val accounts = listOf(AccountReference.iban(iban))

        val response = client.balances(ticket, credentials, accounts)

        when (response) {
            is Response.Redirect -> {
                prefs.set(AppPreferences.Keys.AUTH_CONTEXT_JSON, response.redirect.context.toJson())
                response.redirect.url
            }
            is Response.RedirectHandle -> {
                val url = client.registerRedirectUri(ticket, response.redirectHandle.handle, REDIRECT_URI)
                prefs.set(AppPreferences.Keys.AUTH_CONTEXT_JSON, response.redirectHandle.context.toJson())
                url
            }
            is Response.Result -> {
                response.connectionData?.let {
                    prefs.set(AppPreferences.Keys.CONNECTION_DATA_JSON, it.toJson())
                }
                ""
            }
            is Response.Dialog -> throw YaxiException("Unexpected dialog during auth initiation")
        }
    }

    suspend fun completeAuth() = withContext(Dispatchers.IO) {
        val contextJson = prefs.get(AppPreferences.Keys.AUTH_CONTEXT_JSON)
            ?: throw YaxiException("No pending auth context — call initiateAuth() first")

        val ticket = ticketIssuer.balances()
        val confirmationContext = ConfirmationContext.fromJson(contextJson)

        val response = client.confirmBalances(ticket, confirmationContext)

        when (response) {
            is Response.Result -> {
                val connectionData = response.connectionData
                    ?: throw YaxiException("Auth complete but no connectionData returned")
                prefs.set(AppPreferences.Keys.CONNECTION_DATA_JSON, connectionData.toJson())
                prefs.clear(AppPreferences.Keys.AUTH_CONTEXT_JSON)
                Log.i(TAG, "C24 auth complete, connectionData saved")
            }
            else -> throw YaxiException("Auth confirmation returned unexpected response type")
        }
    }

    private fun extractBalanceString(result: BalancesResult): String {
        val allBalances = result.data.balances.flatMap { it.balances }
        val balance = allBalances.firstOrNull { it.balanceType == BalanceType.BOOKED }
            ?: allBalances.firstOrNull { it.balanceType == BalanceType.AVAILABLE }
            ?: allBalances.firstOrNull()
            ?: throw YaxiException("No balance data returned — check logcat")
        return balance.amount.toString()
    }
}

private val serializationJson = Json { }

private fun ConnectionData.toJson(): String =
    serializationJson.encodeToString(ConnectionData.serializer(), this)

private fun ConnectionData.Companion.fromJson(s: String): ConnectionData =
    serializationJson.decodeFromString(serializer(), s)

private fun ConfirmationContext.toJson(): String =
    serializationJson.encodeToString(ConfirmationContext.serializer(), this)

private fun ConfirmationContext.Companion.fromJson(s: String): ConfirmationContext =
    serializationJson.decodeFromString(serializer(), s)
