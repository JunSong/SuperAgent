-- Images and scanned PDFs are no longer read by a vision model; images and scans are indexed by name only.
DELETE FROM system_setting WHERE setting_key = 'knowledge.vision';
