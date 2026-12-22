# Personal mail dashboard

The existing Mailboxes tab contains Overview (default for connected users), Mailboxes (existing list, setup and plan controls) and Analytics. No additional subscription restriction. Before the first mailbox is connected, onboarding is unchanged.

GET /notifications/stats is available only through the authenticated user API. The server validates 7/30/90 days, time zone and account ownership. The query accepts only current owned account keys, not arbitrary IDs or credentials. The account/time index is added on repository initialization.

Statistics count SEND_NOTIFICATION outbox records by queue creation time, not all messages received at the provider. Filtered messages, messages not queued, deleted records and unavailable historical data are not represented. Counts reflect the current status of that cohort, including retries. The selected calendar period includes today through the current time; comparison uses the preceding equal local calendar period through the same local time. No historical status reconstruction is performed.

Delivery rate is SENT / (SENT + confirmed DEAD); pending and unconfirmed delivery are excluded, and a zero denominator is shown as unavailable. Delay is the queue-to-confirmation average over SENT records with a valid delivered_at. Historic delivery timestamps are not invented. Daily and hourly activity are grouped in the selected device time zone. Top senders include only records with full stored privacy when current privacy is also full; other metadata is absent from the response. The five latest queue events omit subject and sender.

Test with two accounts, different privacy settings, an empty period, 7/30/90 days, and existing mailbox onboarding/management.
