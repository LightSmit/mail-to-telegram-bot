# Mobile inbox beta (06.1)

Existing single-owner beta only. No changes to Mini App routes or UI.
Bearer-protected GET /api/mobile/v1/accounts/{id}/messages?offset=0&limit=20
and GET /api/mobile/v1/accounts/{id}/messages/{uid}?v=UIDVALIDITY.
Inbox only. Both enforce ownership, account lock, quota and session. Free uses the same latest-message window as Mini App. A maximum of two mobile mail requests may run simultaneously. Forward-only accounts cannot list IMAP mail. The service uses its existing IMAP read semantics; there are no explicit mutation routes here. Attachment names are available but downloads are not part of this stage.

Do not deploy until the Gradle test suite passes. Verify 401 without a bearer token; 404 with another owner's account ID; 423 with the account lock enabled; no Mini App regression. Do not copy production tokens or mailbox contents into logs, screenshots or tests.
