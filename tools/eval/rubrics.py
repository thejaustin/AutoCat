"""
Stax-inspired deterministic heuristics, calibration metrics, and pairwise LLM judge rubrics
for offline AutoCat prompt & model evaluation.
"""

from __future__ import annotations

import json
import math
import re
from dataclasses import dataclass, field
from typing import Any

CONFIDENCE_ANCHORS = (0.95, 0.75, 0.50, 0.25)

CONFIDENCE_RUBRIC = """Confidence Rubric (pick the closest anchor):
- 0.95: Unmistakable match (clear app identity and single obvious category)
- 0.75: Clear primary purpose fits this category best
- 0.50: Multi-purpose or genuinely ambiguous between two or more categories
- 0.25: Weak guess or fallback choice"""


# Adapted from Google Stax's Apache-2.0 pairwise evaluator rubric structure:
# Metric Definition -> Criteria -> Discrete Anchored Rubric -> Steps -> 2-line parseable output.
PAIRWISE_SUGGESTION_RUBRIC = """# Instruction
You are an expert evaluator comparing two Android launcher organization outputs (Output A and Output B) for the same user prompt.
Evaluate which output is better according to the Criteria below, then assign A, B, or TIE.

# Evaluation
## Metric Definition
Android Launcher Organization Quality: how practical, concise, non-overlapping, and faithful to the user's app list and custom organization preferences the suggested categories or folders are.

## Criteria Definition
Instruction Following: Strict valid JSON matching the requested schema, no duplicate existing categories, and respects constraints.
Specificity & Coherence: Groupings are intuitive, distinct, and well-named (1-2 words) rather than vague catch-alls.
Groundedness: References only apps actually present in the input list without inventing package names.
Personal Fit: Respects any user custom folders or prior move patterns mentioned in the prompt.

## Rating Rubric
A: Output A is clearly better on instruction following, specificity, groundedness, or personal fit.
TIE: Both outputs are roughly equal in practical quality.
B: Output B is clearly better on instruction following, specificity, groundedness, or personal fit.

## Evaluation Steps
STEP 1: Check both outputs for schema validity and groundedness against the input app list.
STEP 2: Compare specificity, naming clarity, and adherence to user preferences.
STEP 3: Output strictly two lines: line 1 is A, B, or TIE; line 2 is a concise 1-sentence rationale.

# Response Output
Line 1: A | B | TIE
Line 2: Brief rationale.

# Input Prompt
{prompt}

## Output A
{output_a}

## Output B
{output_b}
"""


@dataclass
class CaseEvalResult:
    package: str
    app_name: str
    expected: str
    predicted: str | None
    confidence: float | None
    reasoning: str | None
    valid_json: bool
    in_allowed_tabs: bool
    anchored_confidence: bool
    correct: bool
    latency_ms: float
    prompt_tokens: int | None = None
    completion_tokens: int | None = None
    error: str | None = None


@dataclass
class EvalSummary:
    provider: str
    model: str
    mode: str
    total: int
    valid_json_rate: float
    allowed_tab_rate: float
    anchored_confidence_rate: float
    accuracy: float
    mean_confidence: float
    brier_score: float
    ece: float
    recommended_calibration_factor: float
    p50_latency_ms: float
    p95_latency_ms: float
    total_prompt_tokens: int
    total_completion_tokens: int
    failures: list[dict[str, Any]] = field(default_factory=list)


def extract_and_repair_json(raw_text: str) -> str:
    """Mirrors CategorizationPrompts.extractAndRepairJson in Kotlin."""
    text = raw_text.replace("```json", "").replace("```", "").strip()
    text = re.sub(r"}\s*\{", "},{", text)
    text = re.sub(r"]\s*\[", "],[", text)
    text = re.sub(r'}\s*"', '},"', text)
    text = re.sub(r']\s*"', '],"', text)
    text = re.sub(r",\s*([}\]])", r"\1", text)
    return text.strip()


def is_anchored_confidence(confidence: float | None, tolerance: float = 0.03) -> bool:
    if confidence is None:
        return False
    return any(abs(confidence - anchor) <= tolerance for anchor in CONFIDENCE_ANCHORS)


def build_single_prompt(
    app_name: str,
    app_package: str,
    app_description: str | None,
    available_tabs: list[str],
    user_hints: str = "",
) -> str:
    desc = f"\nDescription: {app_description}" if app_description else ""
    hints = f"\n\n{user_hints}" if user_hints else ""
    tabs = "\n".join(f"- {t}" for t in available_tabs)
    return (
        "You are an expert at categorizing Android apps. Choose the BEST matching category "
        "from the Available Categories list below.\n\n"
        f"App Name: {app_name}\n"
        f"Package: {app_package}{desc}\n\n"
        f"Available Categories:\n{tabs}{hints}\n\n"
        "Instructions:\n"
        "1. Analyze the app's name, package, description, and any user organization preferences above.\n"
        "2. Choose the MOST SPECIFIC category from Available Categories (exact spelling).\n"
        "3. Prefer narrower categories over broad parent categories unless the user's personal "
        "organization patterns indicate otherwise.\n"
        "4. Assign a confidence score using the rubric below.\n"
        "5. Give a concise 1-sentence reason for your choice.\n\n"
        f"{CONFIDENCE_RUBRIC}\n\n"
        'Respond ONLY with valid JSON:\n{\n  "category": "exact category name",\n'
        '  "confidence": 0.95,\n  "reasoning": "brief 1-sentence explanation"\n}'
    )


def build_batch_prompt(
    cases: list[dict[str, Any]],
    available_tabs: list[str],
    user_hints: str = "",
) -> str:
    apps_list = "\n".join(
        f"- {c['name']} ({c['package']})" + (f" - {c['description']}" if c.get("description") else "")
        for c in cases
    )
    tabs = "\n".join(f"- {t}" for t in available_tabs)
    hints = f"\n\n{user_hints}" if user_hints else ""
    return (
        "You are an expert at categorizing Android apps. Categorize EVERY app in the list below "
        "into its BEST matching category from Available Categories.\n\n"
        f"Apps to Categorize:\n{apps_list}\n\n"
        f"Available Categories:\n{tabs}{hints}\n\n"
        "Instructions:\n"
        "1. Categorize every single app using its exact package name as the JSON key.\n"
        "2. Use ONLY exact category names from Available Categories.\n"
        "3. Prefer specific categories over broad ones unless the user's personal organization "
        "preferences above indicate otherwise.\n"
        "4. Score each choice with the confidence rubric below and give a brief 1-sentence reason.\n\n"
        f"{CONFIDENCE_RUBRIC}\n\n"
        'Respond ONLY with valid JSON:\n{\n  "results": {\n    "com.example.package1": {\n'
        '      "category": "exact category name",\n      "confidence": 0.95,\n'
        '      "reasoning": "brief 1-sentence explanation"\n    }\n  }\n}'
    )


def compute_ece(results: list[CaseEvalResult], bins: int = 5) -> float:
    scored = [r for r in results if r.confidence is not None]
    if not scored:
        return 0.0
    n = len(scored)
    ece = 0.0
    for b in range(bins):
        lo = b / bins
        hi = (b + 1) / bins
        bucket = [
            r for r in scored
            if (lo <= (r.confidence or 0.0) < hi) or (b == bins - 1 and (r.confidence or 0.0) == 1.0)
        ]
        if not bucket:
            continue
        avg_conf = sum(r.confidence or 0.0 for r in bucket) / len(bucket)
        avg_acc = sum(1.0 if r.correct else 0.0 for r in bucket) / len(bucket)
        ece += (len(bucket) / n) * abs(avg_acc - avg_conf)
    return ece


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    k = (len(ordered) - 1) * (p / 100.0)
    f = math.floor(k)
    c = math.ceil(k)
    if f == c:
        return ordered[int(k)]
    return ordered[f] * (c - k) + ordered[c] * (k - f)


def summarize(provider: str, model: str, mode: str, results: list[CaseEvalResult]) -> EvalSummary:
    total = len(results)
    if total == 0:
        return EvalSummary(provider, model, mode, 0, 0, 0, 0, 0, 0, 0, 0, 1.0, 0, 0, 0, 0)

    valid_json_rate = sum(1 for r in results if r.valid_json) / total
    allowed_tab_rate = sum(1 for r in results if r.in_allowed_tabs) / total
    anchored_rate = sum(1 for r in results if r.anchored_confidence) / total
    accuracy = sum(1 for r in results if r.correct) / total

    confs = [r.confidence for r in results if r.confidence is not None]
    mean_conf = sum(confs) / len(confs) if confs else 0.0
    brier = (
        sum(((r.confidence or 0.0) - (1.0 if r.correct else 0.0)) ** 2 for r in results) / total
    )
    ece = compute_ece(results)
    # Clamp factor to safe AutoCat ConfidenceCalibrator range
    rec_factor = max(0.70, min(1.30, (accuracy / mean_conf) if mean_conf > 0.05 else 1.0))

    latencies = [r.latency_ms for r in results]
    failures = [
        {
            "package": r.package,
            "name": r.app_name,
            "expected": r.expected,
            "predicted": r.predicted,
            "confidence": r.confidence,
            "error": r.error,
        }
        for r in results
        if not r.correct
    ]

    return EvalSummary(
        provider=provider,
        model=model,
        mode=mode,
        total=total,
        valid_json_rate=round(valid_json_rate, 4),
        allowed_tab_rate=round(allowed_tab_rate, 4),
        anchored_confidence_rate=round(anchored_rate, 4),
        accuracy=round(accuracy, 4),
        mean_confidence=round(mean_conf, 4),
        brier_score=round(brier, 4),
        ece=round(ece, 4),
        recommended_calibration_factor=round(rec_factor, 3),
        p50_latency_ms=round(percentile(latencies, 50), 1),
        p95_latency_ms=round(percentile(latencies, 95), 1),
        total_prompt_tokens=sum(r.prompt_tokens or 0 for r in results),
        total_completion_tokens=sum(r.completion_tokens or 0 for r in results),
        failures=failures,
    )


def parse_pairwise_verdict(raw_text: str) -> tuple[str, str]:
    lines = [line.strip() for line in raw_text.strip().splitlines() if line.strip()]
    if not lines:
        return "TIE", "Empty judge output"
    verdict = lines[0].upper()
    if verdict not in ("A", "B", "TIE"):
        for token in ("A", "B", "TIE"):
            if verdict.startswith(token):
                verdict = token
                break
        else:
            verdict = "TIE"
    rationale = lines[1] if len(lines) > 1 else ""
    return verdict, rationale
