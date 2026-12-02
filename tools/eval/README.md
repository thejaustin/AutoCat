# AutoCat Offline Eval Harness (Stax-Inspired)

Lightweight, zero-dependency evaluation suite for benchmarking AutoCat's categorization prompts, models, confidence calibration, and custom-organization adherence directly in Termux or CI.

## Quick Start

```sh
# 1. Smoke-test the harness offline (no API key required)
python3 tools/eval/eval_autocat.py --provider mock --mode batch
python3 tools/eval/eval_autocat.py --provider mock --mode custom-org

# 2. Benchmark Google Gemini (defaults to gemini-4-hydrogen)
GOOGLE_AI_API_KEY=... python3 tools/eval/eval_autocat.py --provider gemini --mode batch

# 3. Benchmark Claude, OpenAI, or Perplexity (/v1/agent)
ANTHROPIC_API_KEY=... python3 tools/eval/eval_autocat.py --provider claude --model claude-haiku-5-5
OPENAI_API_KEY=... python3 tools/eval/eval_autocat.py --provider openai --model gpt-6-luna
PERPLEXITY_API_KEY=... python3 tools/eval/eval_autocat.py --provider perplexity --model perplexity/sonar

# 4. Benchmark a local Ollama / llama.cpp OpenAI-compatible server
python3 tools/eval/eval_autocat.py --provider local --model qwen3:0.6b \
  --local-url http://127.0.0.1:11434/v1/chat/completions

# 5. Export your own real user overrides from AutoCat's SQLite DB as a golden dataset
python3 tools/eval/eval_autocat.py --export-db /path/to/category_database --dataset my_golden.json
```

## Metrics Tracked (from Google Stax patterns)
- **Tier 1 Heuristics:** Valid JSON rate, exact allowed-tab rate, anchored confidence rubric adherence (`0.95 / 0.75 / 0.50 / 0.25`), batch drop detection.
- **Tier 2 Quality & Calibration:** Exact accuracy, Brier score, Expected Calibration Error (ECE), and suggested `ConfidenceCalibrator` factor (`accuracy / mean_confidence`).
- **Telemetry:** p50 / p95 latency and input/output token counts.
