#!/usr/bin/env python3
"""
AutoCat Stax-inspired Offline Evaluation & Side-by-Side (SxS) Benchmark Harness.

Runs AutoCat's exact categorization prompts against Google AI, Claude, OpenAI,
Perplexity (/v1/agent), a local OpenAI-compatible server (Ollama / llama.cpp), or
a zero-cost --provider mock dry-run, scoring:
  1. Deterministic heuristics (valid JSON, exact allowed category, anchored confidence)
  2. Ground-truth accuracy, Brier score, ECE, and recommended ConfidenceCalibrator factor
  3. Latency percentiles (p50/p95) & token usage
  4. Custom-organization adherence (user folder moves & hints)
  5. Optional DB golden-set export from AutoCat's Room `category_database`

Zero third-party dependencies (runs natively in Termux python3 or `uv run`).
"""

from __future__ import annotations

import argparse
import json
import os
import sqlite3
import sys
import time
import urllib.error
import urllib.request
from dataclasses import asdict
from pathlib import Path
from typing import Any

from rubrics import (
    CaseEvalResult,
    EvalSummary,
    PAIRWISE_SUGGESTION_RUBRIC,
    build_batch_prompt,
    build_single_prompt,
    extract_and_repair_json,
    is_anchored_confidence,
    parse_pairwise_verdict,
    summarize,
)

DEFAULT_MODELS = {
    "gemini": "gemini-4-hydrogen",
    "claude": "claude-haiku-5-5",
    "openai": "gpt-6-luna",
    "perplexity": "perplexity/sonar",
    "local": "local-model",
    "mock": "mock-keyword-baseline",
}


def http_post_json(url: str, headers: dict[str, str], payload: dict[str, Any], timeout: int = 60) -> dict[str, Any]:
    data = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json", **headers}, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", errors="replace")[:400]
        raise RuntimeError(f"HTTP {exc.code}: {body}") from exc


def call_provider(
    provider: str,
    model: str,
    prompt: str,
    local_url: str = "http://127.0.0.1:11434/v1/chat/completions",
    mock_cases: dict[str, str] | None = None,
) -> tuple[str, float, int | None, int | None]:
    t0 = time.perf_counter()

    if provider == "mock":
        # Deterministic offline baseline for CI/smoke testing without API keys
        text = _mock_response(prompt, mock_cases or {})
        return text, (time.perf_counter() - t0) * 1000.0, len(prompt) // 4, len(text) // 4

    if provider == "gemini":
        key = os.environ.get("GOOGLE_AI_API_KEY") or os.environ.get("GEMINI_API_KEY")
        if not key:
            raise RuntimeError("Set GOOGLE_AI_API_KEY or GEMINI_API_KEY")
        url = f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent?key={key}"
        payload = {
            "contents": [{"parts": [{"text": prompt}]}],
            "generationConfig": {"maxOutputTokens": 16000, "responseMimeType": "application/json"},
        }
        resp = http_post_json(url, {}, payload)
        text = resp["candidates"][0]["content"]["parts"][0]["text"]
        usage = resp.get("usageMetadata") or {}
        return (
            text,
            (time.perf_counter() - t0) * 1000.0,
            usage.get("promptTokenCount"),
            usage.get("candidatesTokenCount"),
        )

    if provider == "claude":
        key = os.environ.get("ANTHROPIC_API_KEY")
        if not key:
            raise RuntimeError("Set ANTHROPIC_API_KEY")
        payload: dict[str, Any] = {
            "model": model,
            "max_tokens": 16000,
            "messages": [{"role": "user", "content": prompt}],
        }
        if not model.startswith("claude-3"):
            payload["output_config"] = {"effort": "low"}
        resp = http_post_json(
            "https://api.anthropic.com/v1/messages",
            {"x-api-key": key, "anthropic-version": "2023-06-01"},
            payload,
        )
        blocks = [b.get("text", "") for b in resp.get("content", []) if b.get("type") == "text"]
        text = "".join(blocks)
        usage = resp.get("usage") or {}
        return (
            text,
            (time.perf_counter() - t0) * 1000.0,
            usage.get("input_tokens"),
            usage.get("output_tokens"),
        )

    if provider == "openai":
        key = os.environ.get("OPENAI_API_KEY")
        if not key:
            raise RuntimeError("Set OPENAI_API_KEY")
        payload = {
            "model": model,
            "messages": [{"role": "user", "content": prompt}],
            "max_completion_tokens": 16000,
            "response_format": {"type": "json_object"},
        }
        resp = http_post_json(
            "https://api.openai.com/v1/chat/completions",
            {"Authorization": f"Bearer {key}"},
            payload,
        )
        text = resp["choices"][0]["message"]["content"]
        usage = resp.get("usage") or {}
        return (
            text,
            (time.perf_counter() - t0) * 1000.0,
            usage.get("prompt_tokens"),
            usage.get("completion_tokens"),
        )

    if provider == "perplexity":
        key = os.environ.get("PERPLEXITY_API_KEY")
        if not key:
            raise RuntimeError("Set PERPLEXITY_API_KEY")
        payload = {"model": model, "input": prompt, "effort": "fast", "stream": False}
        resp = http_post_json(
            "https://api.perplexity.ai/v1/agent",
            {"Authorization": f"Bearer {key}"},
            payload,
        )
        text = resp.get("output_text") or ""
        if not text:
            chunks = []
            for item in resp.get("output", []):
                if item.get("type") == "message" or item.get("role") == "assistant":
                    for block in item.get("content", []):
                        if block.get("type") in ("output_text", "text"):
                            chunks.append(block.get("text", ""))
            text = "".join(chunks)
        usage = resp.get("usage") or {}
        return (
            text,
            (time.perf_counter() - t0) * 1000.0,
            usage.get("input_tokens") or usage.get("prompt_tokens"),
            usage.get("output_tokens") or usage.get("completion_tokens"),
        )

    if provider == "local":
        payload = {
            "model": model,
            "messages": [{"role": "user", "content": prompt}],
            "temperature": 0.0,
            "max_tokens": 4096,
        }
        resp = http_post_json(local_url, {}, payload)
        text = resp["choices"][0]["message"]["content"]
        usage = resp.get("usage") or {}
        return (
            text,
            (time.perf_counter() - t0) * 1000.0,
            usage.get("prompt_tokens"),
            usage.get("completion_tokens"),
        )

    raise ValueError(f"Unsupported provider: {provider}")


def _mock_response(prompt: str, truth: dict[str, str]) -> str:
    if '"results"' in prompt:
        results = {}
        for pkg, cat in truth.items():
            if pkg in prompt:
                results[pkg] = {"category": cat, "confidence": 0.95, "reasoning": "Mock baseline match"}
        return json.dumps({"results": results})
    for pkg, cat in truth.items():
        if f"Package: {pkg}" in prompt:
            return json.dumps({"category": cat, "confidence": 0.95, "reasoning": "Mock baseline match"})
    return json.dumps({"category": "Utilities", "confidence": 0.50, "reasoning": "Mock fallback"})


def eval_single_cases(
    cases: list[dict[str, Any]],
    available_tabs: list[str],
    provider: str,
    model: str,
    local_url: str,
    user_hints: str = "",
) -> list[CaseEvalResult]:
    truth_map = {c["package"]: c["expected"] for c in cases}
    results: list[CaseEvalResult] = []
    for case in cases:
        prompt = build_single_prompt(
            case["name"], case["package"], case.get("description"), available_tabs, user_hints
        )
        try:
            raw, latency_ms, p_tok, c_tok = call_provider(provider, model, prompt, local_url, truth_map)
            parsed = json.loads(extract_and_repair_json(raw))
            pred = parsed.get("category")
            conf = float(parsed["confidence"]) if "confidence" in parsed else None
            reasoning = parsed.get("reasoning")
            in_tabs = pred in available_tabs
            results.append(
                CaseEvalResult(
                    package=case["package"],
                    app_name=case["name"],
                    expected=case["expected"],
                    predicted=pred,
                    confidence=conf,
                    reasoning=reasoning,
                    valid_json=True,
                    in_allowed_tabs=in_tabs,
                    anchored_confidence=is_anchored_confidence(conf),
                    correct=(pred == case["expected"]),
                    latency_ms=latency_ms,
                    prompt_tokens=p_tok,
                    completion_tokens=c_tok,
                )
            )
        except Exception as exc:
            results.append(
                CaseEvalResult(
                    package=case["package"],
                    app_name=case["name"],
                    expected=case["expected"],
                    predicted=None,
                    confidence=None,
                    reasoning=None,
                    valid_json=False,
                    in_allowed_tabs=False,
                    anchored_confidence=False,
                    correct=False,
                    latency_ms=0.0,
                    error=str(exc),
                )
            )
    return results


def eval_batch_cases(
    cases: list[dict[str, Any]],
    available_tabs: list[str],
    provider: str,
    model: str,
    local_url: str,
    batch_size: int = 15,
    user_hints: str = "",
) -> list[CaseEvalResult]:
    truth_map = {c["package"]: c["expected"] for c in cases}
    results: list[CaseEvalResult] = []
    for i in range(0, len(cases), batch_size):
        chunk = cases[i : i + batch_size]
        prompt = build_batch_prompt(chunk, available_tabs, user_hints)
        try:
            raw, latency_ms, p_tok, c_tok = call_provider(provider, model, prompt, local_url, truth_map)
            parsed = json.loads(extract_and_repair_json(raw))
            res_map = parsed.get("results", {})
            per_item_latency = latency_ms / max(len(chunk), 1)
            per_p = (p_tok // len(chunk)) if p_tok is not None else None
            per_c = (c_tok // len(chunk)) if c_tok is not None else None
            for case in chunk:
                item = res_map.get(case["package"])
                if not isinstance(item, dict):
                    results.append(
                        CaseEvalResult(
                            package=case["package"],
                            app_name=case["name"],
                            expected=case["expected"],
                            predicted=None,
                            confidence=None,
                            reasoning=None,
                            valid_json=True,
                            in_allowed_tabs=False,
                            anchored_confidence=False,
                            correct=False,
                            latency_ms=per_item_latency,
                            error="Dropped from batch results",
                        )
                    )
                    continue
                pred = item.get("category")
                conf = float(item["confidence"]) if "confidence" in item else None
                results.append(
                    CaseEvalResult(
                        package=case["package"],
                        app_name=case["name"],
                        expected=case["expected"],
                        predicted=pred,
                        confidence=conf,
                        reasoning=item.get("reasoning"),
                        valid_json=True,
                        in_allowed_tabs=(pred in available_tabs),
                        anchored_confidence=is_anchored_confidence(conf),
                        correct=(pred == case["expected"]),
                        latency_ms=per_item_latency,
                        prompt_tokens=per_p,
                        completion_tokens=per_c,
                    )
                )
        except Exception as exc:
            for case in chunk:
                results.append(
                    CaseEvalResult(
                        package=case["package"],
                        app_name=case["name"],
                        expected=case["expected"],
                        predicted=None,
                        confidence=None,
                        reasoning=None,
                        valid_json=False,
                        in_allowed_tabs=False,
                        anchored_confidence=False,
                        correct=False,
                        latency_ms=0.0,
                        error=str(exc),
                    )
                )
    return results


def export_db_to_golden(db_path: Path, out_path: Path) -> int:
    conn = sqlite3.connect(str(db_path))
    cur = conn.cursor()
    tabs = [row[0] for row in cur.execute("SELECT name FROM custom_categories ORDER BY name")]
    rows = cur.execute(
        "SELECT package_name, tab_name FROM app_categories WHERE is_user_override = 1 ORDER BY package_name"
    ).fetchall()
    conn.close()
    dataset = {
        "version": 1,
        "source": str(db_path),
        "available_tabs": tabs,
        "cases": [
            {"package": pkg, "name": pkg.split(".")[-1], "description": None, "expected": cat, "tags": ["user_override"]}
            for pkg, cat in rows
        ],
        "custom_org_cases": [],
    }
    out_path.write_text(json.dumps(dataset, indent=2) + "\n", encoding="utf-8")
    return len(rows)


def print_summary(summary: EvalSummary) -> None:
    print(f"\n=== AutoCat Eval: {summary.provider} / {summary.model} ({summary.mode}) ===")
    print(f"Cases:                 {summary.total}")
    print(f"Accuracy:              {summary.accuracy * 100:.1f}%")
    print(f"Valid JSON rate:       {summary.valid_json_rate * 100:.1f}%")
    print(f"Allowed tab rate:      {summary.allowed_tab_rate * 100:.1f}%")
    print(f"Anchored conf rate:    {summary.anchored_confidence_rate * 100:.1f}%")
    print(f"Mean confidence:       {summary.mean_confidence:.3f}")
    print(f"Brier / ECE:           {summary.brier_score:.4f} / {summary.ece:.4f}")
    print(f"Calibration factor:    {summary.recommended_calibration_factor:.3f}")
    print(f"Latency p50 / p95:     {summary.p50_latency_ms:.1f}ms / {summary.p95_latency_ms:.1f}ms")
    print(f"Tokens (in / out):     {summary.total_prompt_tokens} / {summary.total_completion_tokens}")
    if summary.failures:
        print(f"Misclassifications ({len(summary.failures)}):")
        for f in summary.failures[:10]:
            print(f"  - {f['name']} ({f['package']}): expected={f['expected']} got={f['predicted']} err={f['error']}")


def main() -> int:
    parser = argparse.ArgumentParser(description="AutoCat Stax-inspired Offline Eval & SxS Runner")
    parser.add_argument("--provider", choices=list(DEFAULT_MODELS.keys()), default="mock")
    parser.add_argument("--model", default=None)
    parser.add_argument("--mode", choices=["single", "batch", "custom-org"], default="batch")
    parser.add_argument("--dataset", type=Path, default=Path(__file__).parent / "golden_apps.json")
    parser.add_argument("--limit", type=int, default=0, help="Limit number of test cases (0 = all)")
    parser.add_argument("--batch-size", type=int, default=15)
    parser.add_argument("--local-url", default="http://127.0.0.1:11434/v1/chat/completions")
    parser.add_argument("--out-json", type=Path, default=None, help="Write full JSON report")
    parser.add_argument("--export-db", type=Path, default=None, help="Export user overrides from category_database to --dataset")
    args = parser.parse_args()

    if args.export_db:
        count = export_db_to_golden(args.export_db, args.dataset)
        print(f"Exported {count} user-overridden apps from {args.export_db} -> {args.dataset}")
        return 0

    data = json.loads(args.dataset.read_text(encoding="utf-8"))
    model = args.model or DEFAULT_MODELS[args.provider]

    if args.mode == "custom-org":
        all_results: list[CaseEvalResult] = []
        for scenario in data.get("custom_org_cases", []):
            all_results.extend(
                eval_single_cases(
                    cases=scenario["cases"],
                    available_tabs=scenario["available_tabs"],
                    provider=args.provider,
                    model=model,
                    local_url=args.local_url,
                    user_hints=scenario.get("user_hints", ""),
                )
            )
        summary = summarize(args.provider, model, args.mode, all_results)
    else:
        cases = data["cases"][: args.limit] if args.limit > 0 else data["cases"]
        tabs = data["available_tabs"]
        if args.mode == "single":
            all_results = eval_single_cases(cases, tabs, args.provider, model, args.local_url)
        else:
            all_results = eval_batch_cases(cases, tabs, args.provider, model, args.local_url, args.batch_size)
        summary = summarize(args.provider, model, args.mode, all_results)

    print_summary(summary)

    if args.out_json:
        args.out_json.write_text(
            json.dumps({"summary": asdict(summary), "results": [asdict(r) for r in all_results]}, indent=2) + "\n",
            encoding="utf-8",
        )
        print(f"\nSaved JSON report -> {args.out_json}")

    return 0 if summary.valid_json_rate >= 0.95 else 1


if __name__ == "__main__":
    sys.exit(main())
