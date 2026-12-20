# Mobile attachments (08.2)
Bearer-authenticated GET /api/mobile/v1/accounts/{id}/messages/{uid}/files?v={uidValidity}
returns indexed file metadata and skipped names. GET .../files/{index}?v={uidValidity}
returns a bounded (25 MiB) octet-stream, no public URL. Checks session, lock, owner, quota,
Free history window and inbox UID validity before reading. Rechecks access before response.
No folder mutations or changes to the Mini App routes.
