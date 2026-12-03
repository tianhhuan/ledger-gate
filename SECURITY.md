# Security policy

Use GitHub's **Security → Report a vulnerability** for private disclosure. If private reporting is unavailable, request a private contact channel through a public issue containing no vulnerability details. Include affected versions, impact, and a minimal sanitized example in the private report.

Keep the 32-byte base64-encoded `GW_MASTER_KEY` in a secret manager. Inject it only into the backend and restrict access to the key and its backups. Preserve access to the correct key for encrypted provider credentials and webhook configuration during restore and rotation. Coordinate key changes with data re-encryption.

Keep API secrets, Authorization headers, raw prompts and responses out of persistent audit data, issue reports and diagnostics. Gateway billing and audit store metering and routing metadata. Explicitly configured local media caching can retain generated media files for its configured TTL. Protect the cache directory and include its handling in your retention policy.
