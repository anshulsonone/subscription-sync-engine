# subscription-sync-engine

[![CI](https://github.com/anshulsonone/subscription-sync-engine/actions/workflows/ci.yml/badge.svg)](https://github.com/anshulsonone/subscription-sync-engine/actions/workflows/ci.yml)

On InfoRead (a reading platform I'm building) you can subscribe three ways: on the website through Stripe, in the
iOS app through the App Store, or in the Android app through Google Play (which we handle through RevenueCat). The
rest of the app shouldn't care which one you used. It just needs to know whether you're a paying reader.

This project is the piece that makes that work, pulled out of the main backend. It takes webhooks from both Stripe
and RevenueCat and keeps one subscription record per user.

![screenshot](docs/screenshot.png)

## Why this was harder than expected

Webhooks are messier than they look:

- **The same event can arrive twice.** Each event ID gets "claimed" with an atomic create-if-absent before it's
  applied, so the second copy does nothing.
- **Events arrive out of order.** I keep the timestamp of the last event applied, and anything older is ignored.
  Otherwise a late "expired" could undo a newer renewal.
- **Anyone can call the URL.** Stripe requests are checked against an HMAC signature of the raw body, compared in
  constant time, and rejected if they're more than 5 minutes old (stops replays). RevenueCat uses a shared secret.
- **The server can crash halfway through.** If applying an event fails, the claim is released and the endpoint
  returns a 500, so the provider retries it instead of it being lost.
- **People pay twice.** Someone subscribes on the web, forgets, then buys again on their phone. The second purchase
  doesn't overwrite the first. It gets flagged so an admin can refund one of them. There's also a check before
  checkout that blocks buying a second plan in the first place.
- **One source shouldn't end another.** An old Google Play subscription expiring shouldn't cancel an active Stripe
  one.

Cancelling also doesn't remove access right away. You keep it until the period you paid for runs out.

## The scheduler lock

This came up separately but uses the same trick. The backend runs on several pods, and each one runs the same cron
jobs. Without coordination, everyone got the daily digest email once per pod. Now each run claims a key like
`dailyDigest_2026-11-01`, and only the pod that gets it sends anything. If the claim can't be confirmed, the job is
skipped, because missing one email is better than sending three.

The demo has a button that fires up to 32 pods at once so you can see the difference with and without the lock.

## Running it

```bash
./mvnw spring-boot:run
```

Open http://localhost:8080. The scenarios on the left each reset everything and replay a set of webhooks: a full App
Store lifecycle, a Stripe lifecycle, duplicates, out-of-order events, paying twice, forged requests, and a crash
followed by a retry. These are real signed HTTP requests to the app's own webhook endpoints, not function calls.

It runs with demo secrets. To connect real providers, set `STRIPE_WEBHOOK_SECRET` and
`REVENUECAT_WEBHOOK_AUTHORIZATION`.

## Tests

`./mvnw test` runs 82 tests. Most of the count comes from the lock test, which releases 64 threads at once to fight
over one key, 50 times in a row, and checks that exactly one wins every time. The rest cover each webhook case,
signature checking, and an integration test that starts the app and hits the real endpoints.

## Notes

In production the store is Firestore (`create()` fails if the document exists, which gives the same atomic claim),
Stripe signatures are checked with the official SDK, and flags get emailed to an admin. Here it's in memory so it
runs with nothing else installed.
