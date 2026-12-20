# Mobile API v1 (single-owner beta)

Disabled unless `MOBILE_BETA_OWNER_ID` is a positive Telegram user ID. No changes to the existing Mini App API. Do not expose a test instance using production secrets or a production database copy. The native API supports mailbox metadata only. The existing account lock must remain enabled if in use; the mobile session endpoint rejects access while it is active.

- POST /api/mobile/v1/pair — creates a 5-minute pair ID, display code and independent poll secret.
- Open the private bot deep link `mobile_<id>` and compare the display code; explicit approval by the configured owner is required.
- POST /api/mobile/v1/exchange — JSON {id, secret}; result pending, slow_down, expired or approved and a token. The result is one-time. Network loss after exchange requires a new pairing.
- GET /api/mobile/v1/session — Authorization: Bearer <token>; returns mailbox ID, name, email and status only.
- POST /api/mobile/v1/logout — revokes the token; success is 204.

Pairings are bounded in memory and disappear at restart. A successful exchange rotates the single beta session. Session digests expire after 30 days, and deletion of the bot user cascades to sessions. Do not log request bodies, secrets, or Authorization headers. Verify server TLS normally and do not redirect authentication requests.

Test with `./gradlew test` before deployment. For an isolated instance, verify that a second Telegram account cannot approve, a consumed pair cannot be exchanged twice, a wrong secret fails, logout revokes, and the Mini App continues working. Disable the flag if anything fails. Do not treat this pilot as a general release or a replacement for the existing account lock.
