-- A shared API key can be dedicated to a single non-OpenAI/Anthropic CLI (CodeBuddy) that speaks its own
-- protocol and can't be driven by the generic two-endpoint pool. cli_target is null for generic pool keys.
ALTER TABLE api_key ADD COLUMN IF NOT EXISTS cli_target VARCHAR(32);
ALTER TABLE api_key ADD COLUMN IF NOT EXISTS codebuddy_base VARCHAR(1024);
