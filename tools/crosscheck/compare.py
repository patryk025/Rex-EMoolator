"""Compare crosscheck reports per engine, independently of replay grouping."""
import argparse
import json
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path

OUTCOMES = ("PASS", "PARTIAL", "FAIL", "SKIPPED")
FIELDS = ("case", "engines", "variant", "outcome", "stateMatched", "stateChecks",
          "resultMatched", "resultChecks")


def index(rows):
    pairs = {}
    for row in rows:
        if row["outcome"] not in OUTCOMES or not row["engines"]:
            raise ValueError(f"Invalid verdict for {row['case']}")
        for engine in row["engines"]:
            key = row["case"], engine
            if key in pairs:
                raise ValueError(f"Duplicate verdict for {key}")
            pairs[key] = row
    if not pairs:
        raise ValueError("Empty crosscheck report")
    return pairs


def classify(before, after):
    if before is None:
        return "New"
    if after is None:
        return "Regressions" if before["outcome"] == "PASS" else "Removed"
    old, new = before["outcome"], after["outcome"]
    if old == "PASS" and new != "PASS":
        return "Regressions"
    if new == "PASS" and old != "PASS":
        return "Improvements"
    # The unit tests these cases replaced asserted object state, so losing any of it fails
    # too, although a method that returns too much keeps most cases PARTIAL.
    if new != "SKIPPED" and before["stateChecks"] == after["stateChecks"] and after["stateMatched"] < before["stateMatched"]:
        return "Regressions"
    if old != new:
        if old == "SKIPPED":
            return "New"
        return "Improvements" if new == "PARTIAL" else "Warnings"
    if new == "PARTIAL":
        if any(before[k] != after[k] for k in ("stateChecks", "resultChecks")):
            return "Changed coverage"
        delta = [after[k] - before[k] for k in ("stateMatched", "resultMatched")]
        if min(delta) < 0:
            return "Warnings"
        if max(delta) > 0:
            return "Improvements"
    return None


def describe(row):
    if not row:
        return "—"
    return (f"{row['outcome']} ({row['stateMatched']}/{row['stateChecks']}, "
            f"{row['resultMatched']}/{row['resultChecks']})")


def counts(pairs):
    return Counter(row["outcome"] for row in pairs.values())


def compare(previous, current, report):
    old = index(previous["rows"]) if previous else {}
    new = index(current)
    changes = defaultdict(list)
    if previous:
        for key in sorted(old.keys() | new.keys()):
            before, after = old.get(key), new.get(key)
            kind = classify(before, after)
            if kind:
                changes[kind].append((*key, describe(before), describe(after)))

    lines = ["## Engine crosscheck", "", "Counts are per case and engine.", ""]
    if previous:
        lines.append(f"Baseline commit `{previous['commit']}`")
    else:
        lines.append("No baseline yet. The first successful main push will establish it.")
    lines.extend(["", "| Outcome | Baseline | Current | Change |", "|---|---:|---:|---:|"])
    a, b = counts(old), counts(new)
    for status in OUTCOMES:
        delta = f"{b[status] - a[status]:+}" if previous else "—"
        lines.append(f"| {status} | {a[status] if previous else '—'} | {b[status]} | {delta} |")
    lines.extend(["", "Details show matched state checks and return values. "
                  "See the engine-crosscheck artifact for all changes."])
    for kind in ("Regressions", "Warnings", "Improvements", "Changed coverage", "New", "Removed"):
        rows = changes.get(kind, [])
        if rows:
            lines.extend(["", f"### {kind} ({len(rows)})", "",
                          "| Case | Engine | Before | After |", "|---|---|---|---|"])
            for case, engine, before, after in rows[:20]:
                lines.append(f"| `{case}` | `{engine}` | {before} | {after} |")
    if previous and not changes:
        lines.extend(["", "No changes."])
    (report / "changes.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    (report / "changes.json").write_text(json.dumps(changes, indent=2), encoding="utf-8")
    return changes


def publish(directory, commit, rows):
    directory.mkdir(parents=True, exist_ok=True)
    history_file = directory / "history.json"
    history = json.loads(history_file.read_text(encoding="utf-8")) if history_file.exists() else []
    pairs = index(rows)
    variants = defaultdict(Counter)
    for row in pairs.values():
        variants[row["variant"]][row["outcome"]] += 1
    entry = dict(commit=commit, date=datetime.now(timezone.utc).isoformat(),
                 totals=counts(pairs), variants=variants)
    history.append(entry)
    baseline = dict(commit=commit, rows=[{k: row[k] for k in FIELDS} for row in rows])
    (directory / "baseline.json").write_text(json.dumps(baseline, indent=2) + "\n", encoding="utf-8")
    history_file.write_text(json.dumps(history, indent=2) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--publish", metavar="COMMIT")
    args = parser.parse_args()
    baseline = args.directory / "baseline.json"
    if baseline.exists() != (args.directory / "history.json").exists():
        raise ValueError("Incomplete crosscheck history")
    previous = json.loads(baseline.read_text(encoding="utf-8")) if baseline.exists() else None
    current = json.loads((args.report / "summary.json").read_text(encoding="utf-8"))
    changes = compare(previous, current, args.report)
    if changes.get("Warnings"):
        print(f"::warning::{len(changes['Warnings'])} weaker crosscheck results")
    if changes.get("Regressions"):
        raise SystemExit(f"{len(changes['Regressions'])} case/engine pairs regressed")
    if args.publish and (not previous or previous["commit"] != args.publish):
        publish(args.directory, args.publish, current)


if __name__ == "__main__":
    main()
