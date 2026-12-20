# Mobile inbox flags (08)
POST /api/mobile/v1/accounts/{id}/messages/{uid}/flags?v={uidValidity}
Bearer token; JSON object with flag ("seen" or "starred") and boolean value. 204 on success.
Existing mobile beta owner, account gate, quota and Free-window checks apply. No delete, archive, or move endpoint.
Seen uses IMAP; starred uses the existing Mini App star repository. No offline writes or automatic retries.
