package com.herchenmx.c24monitor.data

import android.content.Context
import android.util.Log
import com.herchenmx.c24monitor.BuildConfig
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tech.yaxi.routex.client.RoutexClient
import tech.yaxi.routex.models.AccountReference
import tech.yaxi.routex.models.AuthenticatedDecodeError
import tech.yaxi.routex.models.BalanceType
import tech.yaxi.routex.models.BalancesResult
import tech.yaxi.routex.models.ConfirmationContext
import tech.yaxi.routex.models.ConnectionData
import tech.yaxi.routex.models.ConnectionId
import tech.yaxi.routex.models.Credentials
import tech.yaxi.routex.models.DialogInput
import tech.yaxi.routex.models.InterruptError
import tech.yaxi.routex.models.InvalidTicketError
import tech.yaxi.routex.models.ProviderError
import tech.yaxi.routex.models.ProviderErrorCode
import tech.yaxi.routex.models.Response
import tech.yaxi.routex.models.RoutexError
import tech.yaxi.routex.models.Ticket
import tech.yaxi.routex.models.TicketError
import tech.yaxi.routex.models.TicketErrorCode
import tech.yaxi.routex.models.UnexpectedError
import tech.yaxi.routex.tickets.RoutexTicketIssuer
import java.io.IOException

class YaxiAuthException(val httpCode: Int, hint: String = "") : Exception(
    if (hint.isNotEmpty()) hint else "YAXI API auth error: HTTP $httpCode"
)
class BankSessionException(message: String) : Exception(message)
class YaxiException(message: String) : Exception(message)

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
class YaxiRepository(private val context: Context) {

    companion object {
        private const val TAG = "YaxiRepository"
        const val CONNECTION_ID = "connection-72724840-0312-4953-980c-2bc0a8efce97"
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
            val ticket = call("getting YAXI ticket") { ticketIssuer.balances() }
            val accounts = listOf(AccountReference.iban(iban, "EUR"))
            val response = call("fetching C24 balance") { client.balances(ticket, connectionData, accounts) }
            when (response) {
                is Response.Result -> {
                    val balancesResult = call("decoding balance response") { response.authenticated.decodeUnverified() }
                    val balance = extractBalanceString(balancesResult)
                    val newJson = response.connectionData?.toJson()
                    Pair(balance, newJson)
                }
                is Response.Redirect -> throw BankSessionException("C24 session expired — tap Connect C24 to re-authenticate")
                is Response.RedirectHandle -> throw BankSessionException("C24 session expired — tap Connect C24 to re-authenticate")
                is Response.Dialog -> throw BankSessionException("C24 requires interaction — open app and tap Connect C24")
            }
        }

    suspend fun initiateAuth(iban: String, mobileNumber: String, pin: String): String = withContext(Dispatchers.IO) {
        val ticket = call("getting YAXI ticket") { ticketIssuer.balances() }
        prefs.set(AppPreferences.Keys.AUTH_TICKET_JWT, ticket.raw)
        val credentials = Credentials(connectionId = ConnectionId(CONNECTION_ID), userId = mobileNumber, password = pin)
        val accounts = listOf(AccountReference.iban(iban, "EUR"))
        Log.d(TAG, "initiateAuth: sending balances request to YAXI")
        val response = call("starting C24 auth") { client.balances(ticket, credentials, accounts, recurringConsents = true) }
        Log.d(TAG, "initiateAuth: YAXI responded with ${response::class.simpleName}")
        when (response) {
            is Response.Redirect -> {
                prefs.set(AppPreferences.Keys.AUTH_CONTEXT_JSON, response.redirect.context.toJson())
                response.redirect.url
            }
            is Response.RedirectHandle -> {
                val url = call("registering redirect URI") {
                    client.registerRedirectUri(ticket, response.redirectHandle.handle, REDIRECT_URI)
                }
                prefs.set(AppPreferences.Keys.AUTH_CONTEXT_JSON, response.redirectHandle.context.toJson())
                url
            }
            is Response.Result -> {
                response.connectionData?.let { prefs.set(AppPreferences.Keys.CONNECTION_DATA_JSON, it.toJson()) }
                ""
            }
            is Response.Dialog -> {
                val input = response.dialog.input
                if (input !is DialogInput.Confirmation) {
                    throw YaxiException("C24 auth requires unsupported interaction (${input::class.simpleName})")
                }
                prefs.set(AppPreferences.Keys.AUTH_CONTEXT_JSON, input.context.toJson())
                "dialog://"
            }
        }
    }

    suspend fun completeAuth() = withContext(Dispatchers.IO) {
        val contextJson = prefs.get(AppPreferences.Keys.AUTH_CONTEXT_JSON)
            ?: throw YaxiException("No pending auth — tap Connect C24 first")
        val ticketRaw = prefs.get(AppPreferences.Keys.AUTH_TICKET_JWT)
            ?: throw YaxiException("No pending ticket — tap Connect C24 first")
        val ticket = Ticket.Balances(ticketRaw)
        val confirmationContext = ConfirmationContext.fromJson(contextJson)
        val response = call("confirming C24 auth") { client.confirmBalances(ticket, confirmationContext) }
        when (response) {
            is Response.Result -> {
                val connectionData = response.connectionData
                    ?: throw YaxiException("Auth completed but C24 returned no connection token")
                prefs.set(AppPreferences.Keys.CONNECTION_DATA_JSON, connectionData.toJson())
                prefs.clear(AppPreferences.Keys.AUTH_CONTEXT_JSON)
                prefs.clear(AppPreferences.Keys.AUTH_TICKET_JWT)
                val balancesResult = call("decoding balance from auth response") { response.authenticated.decodeUnverified() }
                val balance = extractBalanceString(balancesResult)
                prefs.set(AppPreferences.Keys.LAST_BALANCE, balance)
                prefs.set(AppPreferences.Keys.LAST_SUCCESSFUL_POLL_MS, System.currentTimeMillis())
                Log.i(TAG, "C24 auth complete, balance=$balance, connectionData saved")
            }
            else -> throw YaxiException("Unexpected response type after auth confirmation: ${response::class.simpleName}")
        }
    }

    private suspend fun <T> call(doing: String, block: suspend () -> T): T {
        try {
            return try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: TicketError) {
                val hint = when (e.code) {
                    TicketErrorCode.MISSING_KEY, TicketErrorCode.UNKNOWN_KEY,
                    TicketErrorCode.EXPIRED_KEY, TicketErrorCode.KEY_ENVIRONMENT_MISMATCH ->
                        "YAXI API key is wrong or expired — check YAXI_KEY_ID / YAXI_KEY_SECRET in GitHub Secrets (${e.code})"
                    TicketErrorCode.EXPIRED ->
                        "YAXI ticket expired — try again"
                    else ->
                        "YAXI ticket error (${e.code}): ${e.error}"
                }
                throw YaxiAuthException(0, "While $doing: $hint")
            } catch (e: InvalidTicketError) {
                throw YaxiAuthException(0, "While $doing: YAXI API key is invalid — check GitHub Secrets")
            } catch (e: ProviderError) {
                val hint = when (e.code) {
                    ProviderErrorCode.MAINTENANCE -> "C24 is under maintenance — try again later"
                    else -> "C24 error: ${e.userMessage}"
                }
                throw BankSessionException("While $doing: $hint")
            } catch (e: InterruptError) {
                throw YaxiException("While $doing: request interrupted — try again")
            } catch (e: UnexpectedError) {
                throw YaxiException("While $doing: ${e.userMessage ?: e.message ?: "unexpected error from YAXI"}")
            } catch (e: AuthenticatedDecodeError) {
                throw YaxiException("While $doing: could not decode C24 response — try reconnecting")
            } catch (e: RoutexError) {
                throw YaxiException("While $doing: ${e.message}")
            } catch (e: IOException) {
                throw YaxiException("While $doing: no internet connection — check connectivity")
            } catch (e: Exception) {
                throw YaxiException("While $doing: ${e.javaClass.simpleName}: ${e.message}")
            }
        } catch (e: Exception) {
            if (e !is CancellationException) {
                client.traceId?.let { Log.e(TAG, "YAXI trace ID ($doing): $it") }
            }
            throw e
        }
    }

    private fun extractBalanceString(result: BalancesResult): String {
        val allBalances = result.data.balances.flatMap { it.balances }
        val balance = allBalances.firstOrNull { it.balanceType == BalanceType.BOOKED }
            ?: allBalances.firstOrNull { it.balanceType == BalanceType.AVAILABLE }
            ?: allBalances.firstOrNull()
            ?: throw YaxiException("No balance data returned — check logcat")
        return "${balance.amount.toStringExpanded()} ${balance.currency}"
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
