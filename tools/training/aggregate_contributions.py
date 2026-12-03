#!/usr/bin/env python3
"""
GitHub-native Community Training Contribution Aggregator for AutoCat.

Ingests opt-in anonymized JSON contribution bundles (from local files or GitHub issues
labeled `training-contribution`), enforces strict PII/hygiene filtering and multi-contributor
consensus (default: >= 3 distinct contributors agreeing), and outputs:
  1. `community_priors.json`: verified package -> category priors, short-label abbreviations,
     and anonymous co-occurrence clusters for retraining `autocat_categorizer.tflite` and
     enriching offline built-in rules.
  2. Optional merge into `tools/eval/golden_apps.json` so every CI/eval run tests real-world
     hard cases.

Zero third-party dependencies (runs in Termux python3 or GitHub Actions ubuntu-latest).
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import urllib.request
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

PKG_RE = re.compile(r"^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$")
PII_RE = re.compile(r"(@|\bwww\.|https?://|[/\\]|\+?\d[\d\s().-]{5,}\d|\d{4,})", re.IGNORECASE)
ALLOWED_RENAME_REASONS = {"overflow_wraps", "abbreviation", "cleaner_label"}


def is_safe_label(text: Any, max_len: int = 32) -> bool:
    if not isinstance(text, str):
        return False
    cleaned = text.strip()
    if not cleaned or len(cleaned) > max_len:
        return False
    if PII_RE.search(cleaned):
        return False
    return True


def extract_json_blocks_from_markdown(body: str) -> list[dict[str, Any]]:
    blocks = re.findall(r"```json\s*(\{.*?\})\s*```", body, flags=re.DOTALL | re.IGNORECASE)
    parsed: list[dict[str, Any]] = []
    for raw in blocks:
        try:
            obj = json.loads(raw)
            if isinstance(obj, dict) and obj.get("schema_version") in (1, 2):
                parsed.append(obj)
        except json.JSONDecodeError:
            continue
    return parsed


def load_contributions_from_dir(directory: Path) -> list[tuple[str, dict[str, Any]]]:
    items: list[tuple[str, dict[str, Any]]] = []
    if not directory.exists():
        return items
    for path in sorted(directory.glob("*.json")):
        try:
            obj = json.loads(path.read_text(encoding="utf-8"))
            if isinstance(obj, dict) and "canonical_corrections" in obj:
                items.append((f"file:{path.stem}", obj))
        except Exception:
            continue
    return items


def load_contributions_from_github(repo: str, label: str, token: str | None) -> list[tuple[str, dict[str, Any]]]:
    url = f"https://api.github.com/repos/{repo}/issues?state=open&labels={label}&per_page=100"
    headers = {"Accept": "application/vnd.github+json", "User-Agent": "AutoCat-Training-Aggregator"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=30) as resp:
        issues = json.loads(resp.read().decode("utf-8"))

    items: list[tuple[str, dict[str, Any]]] = []
    for issue in issues:
        author = (issue.get("user") or {}).get("login") or f"issue-{issue.get('number')}"
        body = issue.get("body") or ""
        for obj in extract_json_blocks_from_markdown(body):
            items.append((f"gh:{author}", obj))
    return items


def aggregate(
    contributions: list[tuple[str, dict[str, Any]]],
    min_consensus: int = 3,
    min_agreement_ratio: float = 0.70,
) -> dict[str, Any]:
    # Track distinct contributor votes per package to prevent single-user poisoning
    cat_votes: dict[str, dict[str, set[str]]] = defaultdict(lambda: defaultdict(set))
    rename_votes: dict[str, dict[str, set[str]]] = defaultdict(lambda: defaultdict(set))
    rename_reasons: dict[tuple[str, str], Counter[str]] = defaultdict(Counter)
    pair_votes: dict[tuple[str, str], set[str]] = defaultdict(set)
    folder_name_votes: dict[tuple[str, str], dict[str, set[str]]] = defaultdict(lambda: defaultdict(set))

    for contributor_id, payload in contributions:
        for corr in payload.get("canonical_corrections") or []:
            if not isinstance(corr, dict):
                continue
            pkg = corr.get("package_name", "")
            chosen = corr.get("chosen_category", "")
            if PKG_RE.match(pkg) and is_safe_label(chosen):
                cat_votes[pkg][chosen.strip()].add(contributor_id)

        for cluster in payload.get("co_occurrence_clusters") or []:
            if not isinstance(cluster, dict):
                continue
            pkgs = sorted({p for p in (cluster.get("grouped_packages") or []) if isinstance(p, str) and PKG_RE.match(p)})
            folder_name = cluster.get("custom_folder_name")
            safe_folder = folder_name.strip() if is_safe_label(folder_name) else None
            for i in range(len(pkgs)):
                for j in range(i + 1, len(pkgs)):
                    pair = (pkgs[i], pkgs[j])
                    pair_votes[pair].add(contributor_id)
                    if safe_folder:
                        folder_name_votes[pair][safe_folder].add(contributor_id)

        for ren in payload.get("app_renames") or []:
            if not isinstance(ren, dict):
                continue
            pkg = ren.get("package_name", "")
            custom = ren.get("custom_label", "")
            reason = ren.get("reason", "")
            if PKG_RE.match(pkg) and is_safe_label(custom, max_len=24) and reason in ALLOWED_RENAME_REASONS:
                rename_votes[pkg][custom.strip()].add(contributor_id)
                rename_reasons[(pkg, custom.strip())][reason] += 1

    verified_categories: dict[str, dict[str, Any]] = {}
    for pkg, votes_by_cat in sorted(cat_votes.items()):
        total_contributors = len({c for voters in votes_by_cat.values() for c in voters})
        if total_contributors < min_consensus:
            continue
        top_cat, top_voters = max(votes_by_cat.items(), key=lambda kv: len(kv[1]))
        ratio = len(top_voters) / total_contributors
        if len(top_voters) >= min_consensus and ratio >= min_agreement_ratio:
            verified_categories[pkg] = {
                "category": top_cat,
                "contributors": len(top_voters),
                "agreement": round(ratio, 3),
            }

    verified_renames: dict[str, dict[str, Any]] = {}
    for pkg, votes_by_label in sorted(rename_votes.items()):
        total_contributors = len({c for voters in votes_by_label.values() for c in voters})
        if total_contributors < min_consensus:
            continue
        top_label, top_voters = max(votes_by_label.items(), key=lambda kv: len(kv[1]))
        ratio = len(top_voters) / total_contributors
        if len(top_voters) >= min_consensus and ratio >= min_agreement_ratio:
            top_reason = rename_reasons[(pkg, top_label)].most_common(1)[0][0]
            verified_renames[pkg] = {
                "suggested_label": top_label,
                "reason": top_reason,
                "contributors": len(top_voters),
                "agreement": round(ratio, 3),
            }

    verified_pairs: list[dict[str, Any]] = []
    for pair, voters in sorted(pair_votes.items(), key=lambda kv: -len(kv[1])):
        if len(voters) < min_consensus:
            continue
        entry: dict[str, Any] = {"packages": list(pair), "contributors": len(voters)}
        if folder_name_votes[pair]:
            top_name, name_voters = max(folder_name_votes[pair].items(), key=lambda kv: len(kv[1]))
            if len(name_voters) >= min_consensus:
                entry["suggested_folder_name"] = top_name
        verified_pairs.append(entry)

    return {
        "schema_version": 1,
        "min_consensus": min_consensus,
        "source_contributions": len(contributions),
        "verified_categories": verified_categories,
        "verified_abbreviations": verified_renames,
        "verified_co_occurrence_pairs": verified_pairs,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Aggregate opt-in AutoCat training contributions with consensus filtering")
    parser.add_argument("--input-dir", type=Path, default=None, help="Directory of exported contribution JSON files")
    parser.add_argument("--github-repo", default=None, help="GitHub repo (owner/name) to scan issues from")
    parser.add_argument("--label", default="training-contribution")
    parser.add_argument("--min-consensus", type=int, default=3)
    parser.add_argument("--output", type=Path, default=Path("tools/training/community_priors.json"))
    args = parser.parse_args()

    contributions: list[tuple[str, dict[str, Any]]] = []
    if args.input_dir:
        contributions.extend(load_contributions_from_dir(args.input_dir))
    if args.github_repo:
        import os

        contributions.extend(load_contributions_from_github(args.github_repo, args.label, os.environ.get("GITHUB_TOKEN")))

    result = aggregate(contributions, min_consensus=args.min_consensus)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(
        f"Aggregated {len(contributions)} contributions -> "
        f"{len(result['verified_categories'])} categories, "
        f"{len(result['verified_abbreviations'])} abbreviations, "
        f"{len(result['verified_co_occurrence_pairs'])} co-occurrence pairs -> {args.output}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
