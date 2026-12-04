# Balance Automation Flow

An Android app that monitors a C24 Bank current account and sends an SMS when the balance changes — built as a personal finance automation tool and an exercise in PSD2 Open Banking integration on Android.

---

## What it does

1. Authenticates with C24 Bank via PSD2 decoupled SCA (a push-notification approval flow, not screen-scraping)
2. Polls the account balance on a configurable interval using WorkManager
3. Sends an SMS to a configured number when the balance changes

The app runs entirely on-device. No backend server. No third-party cloud storing your bank data.

---

## Technical highlights

### PSD2 / Open Banking via YAXI Routex

The app uses the [YAXI Routex](https://docs.yaxi.tech) client library (`tech.yaxi:routex-client`) to talk to C24 Bank through the PSD2 AIS (Account Information Service) interface.

The C24 connection uses **decoupled SCA** — the bank sends a push notification to the user's C24 app, the user approves it there, and the app then confirms the flow:

```
initiateAuth()
  → client.balances(ticket, credentials, accounts, recurringConsents = true)
  → Response.Dialog (DialogInput.Confirmation)      # push sent to C24 app

user approves in C24 app

completeAuth()
  → client.confirmBalances(ticket, confirmationContext)
  → Response.Result { authenticated: JWT, connectionData: ConnectionData }
```

Key implementation details:
- **`recurringConsents = true`** is required so C24 returns a persistent `ConnectionData` token. Without it, the response has `connectionData = null` and every poll would require a new SCA approval.
- **Ticket reuse**: `ConfirmationContext` is cryptographically bound to the original `Ticket.Balances`. Issuing a new ticket for `confirmBalances()` causes a "Context and ticket do not match" error. The original ticket's raw JWT is stored in DataStore and reconstructed with `Ticket.Balances(raw)`.
- **Balance is in the confirmation response**: the `Response.Result` from `confirmBalances()` already carries the balance JWT, so the app decodes and stores the balance immediately on auth completion without an extra network call.

### Error handling

The YAXI library surfaces a hierarchy of typed exceptions (`TicketError`, `ProviderError`, `InterruptError`, `UnexpectedError`, etc.). Rather than propagating these raw, `YaxiRepository` maps each to a human-readable, actionable message — distinguishing between, for example, an expired API key, a C24 maintenance window, a lost internet connection, and an expired bank session — so the error banner in the UI tells the user exactly what went wrong and what to do next, rather than showing a raw exception class name.

### WorkManager for background polling

A `CoroutineWorker` handles balance polling. On each run it:
1. Fetches a fresh `Ticket.Balances` from YAXI
2. Calls `client.balances(ticket, connectionData, accounts)` — non-interactive, no user prompt
3. Compares the new balance against the stored value
4. Sends an SMS if the balance changed

WorkManager handles retries, battery optimisation, and scheduling constraints automatically.

The entire flow — polling, balance comparison, and SMS dispatch — runs in the background via WorkManager without interrupting the user. If a poll fails (network error, expired bank session, bad API key), the app surfaces a push notification so the failure doesn't go unnoticed, rather than silently dropping it.

### Security constraints

| What | Where |
|---|---|
| `YAXI_KEY_ID` / `YAXI_KEY_SECRET` | GitHub Secrets → injected into `BuildConfig` at CI build time only |
| IBAN | DataStore on device only — never in source, BuildConfig, or logs |
| C24 mobile number / PIN | DataStore on device only |
| APK distribution | GitHub Actions workflow artifact (requires GitHub login) — not a public release |

Credentials are never hardcoded and never leave the device.

### Stack

- **Language**: Kotlin
- **UI**: ViewBinding, Material 3
- **Async**: Coroutines, StateFlow, `combine`
- **Background**: WorkManager / `CoroutineWorker` (AndroidX, `work-runtime-ktx`)
- **Persistence**: DataStore Preferences
- **Open Banking**: YAXI Routex (`routex-client`, `routex-tickets`, `routex-models`)
- **CI**: GitHub Actions — builds debug APK and uploads as a workflow artifact

---

## Architecture

```
MainActivity
  └── MainViewModel (AndroidViewModel)
        ├── AppPreferences (DataStore)
        └── YaxiRepository
              ├── RoutexClient        (interactive auth + balance fetch)
              └── RoutexTicketIssuer  (JWT ticket minting)

BalanceWorker (CoroutineWorker)
  ├── AppPreferences
  ├── YaxiRepository
  └── SmsManager
```

`MainViewModel` exposes a single `uiState: StateFlow<UiState>` composed from five DataStore flows via `combine`. A separate `isDialogPending: StateFlow<Boolean>` drives the button state during the SCA approval window without touching the main combine chain.

---

## CI / Build

Pushing to `main` or triggering `workflow_dispatch` builds a debug APK. API keys are injected via repository secrets:

```yaml
YAXI_KEY_ID: ${{ secrets.YAXI_KEY_ID_NEW }}
YAXI_KEY_SECRET: ${{ secrets.YAXI_KEY_SECRET_NEW }}
```

The APK is uploaded as a workflow artifact — download requires a GitHub login.

---

## Why this exists

C24 Bank doesn't offer balance alerts for free accounts. This app fills that gap using the bank's own regulated PSD2 API rather than credential stuffing or screen-scraping, with the goal of running indefinitely on a spare Android device.
