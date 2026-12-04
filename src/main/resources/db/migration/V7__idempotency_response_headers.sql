-- A replayed response must carry the same headers as the original, not only the same status and
-- body: Content-Type (application/json vs application/problem+json) and Location (where the new
-- hold or booking lives). Stored as a small JSON object, e.g. {"Location": "/api/v1/holds/..."}.
ALTER TABLE idempotency_key ADD COLUMN response_headers jsonb;
