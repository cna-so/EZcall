# EZcall connection reports

Deploy `server.cjs` and `reports.cjs` together in the existing Node.js push service. Keep `EZCALL_PUSH_DATABASE` pointed at the existing SQLite file on the persistent volume. The server creates the report table on startup. Generate a random 32-byte read token, format it as lowercase hex, and set `EZCALL_REPORT_READ_KEY_SHA256` to the lowercase SHA-256 hash of that 64-character string. Keep the token in the operator’s secret store. Report routes return HTTP 503 until the hash is configured.

The Sender posts schema 1 JSON to `POST /v1/reports` after acknowledgment. Sender, Android Receiver and iPhone can also post a schema 2 connection test after the user confirms that upload. The test records the role, technical device settings and up to two attempts with stage names, elapsed time and optional Bluetooth error codes. The server validates the diagnostic fields, caps report size and intake, and removes reports after 30 days. It stores the report and its receipt time in SQLite.

Read the latest 50 reports with `GET /v1/reports` and the `Authorization: Bearer` header using the read token. Pass the response’s `next_before` as `?before=<id>` to read the next page. Use HTTPS for both methods. Keep the token and response bodies out of logs and shared chats.

Run the push and report tests with `node --test services/push/server.test.cjs` from the repository root.
