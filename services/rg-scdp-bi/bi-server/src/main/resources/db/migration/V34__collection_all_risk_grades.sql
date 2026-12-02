-- Existing cohorts retain their original members and original lock time.
ALTER TABLE bi_collection_cohort ADD COLUMN all_risks_locked_at DATETIME(6) NULL;
