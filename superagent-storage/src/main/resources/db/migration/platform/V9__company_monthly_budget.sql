-- A company's monthly allowance is a budget in US dollars, not a token count.
ALTER TABLE company DROP COLUMN IF EXISTS monthly_tokens;
ALTER TABLE company ADD COLUMN IF NOT EXISTS monthly_budget_usd DOUBLE PRECISION;
