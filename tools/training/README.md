# AutoCat GitHub-Native Community Training Pipeline

Zero-server, transparent pipeline for turning opt-in anonymized AutoCat user exports into verified offline priors, abbreviation suggestions, and TFLite training data.

## How It Works
1. Users who opt in under **Settings -> AI Engine -> Personal Learning & Training** export (and can inspect) a stripped JSON bundle containing:
   - Anonymized canonical category corrections (`package_name`, `android_category`, `predicted_category -> chosen_category`)
   - Optional folder-name-free co-occurrence clusters (or sanitized custom folder names only if the user explicitly enabled folder-name sharing)
   - Optional non-personal app rename abbreviations (`overflow_wraps`, `abbreviation`, `cleaner_label` — never `personal` renames)
2. Users can paste/attach the inspected JSON in a GitHub Issue labeled `training-contribution`.
3. The weekly GitHub Action (`.github/workflows/community_training_ingest.yml`) runs `aggregate_contributions.py`:
   - Rejects malformed package IDs and any strings matching PII patterns (emails, URLs, long digit runs).
   - Counts **distinct contributors per vote** (default `min_consensus = 3`, `>= 70%` agreement) to prevent single-user poisoning.
   - Writes verified priors to `tools/training/community_priors.json` for retraining `autocat_categorizer.tflite`, expanding built-in offline rules, and growing `tools/eval/golden_apps.json`.
