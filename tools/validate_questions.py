"""Validates the Taproom Quiz question bank in app/src/main/assets/questions."""
import json
import sys
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
QDIR = ROOT / "app" / "src" / "main" / "assets" / "questions"
# The bank grows over releases; each theme must stay playable for a long
# time, so the validator only enforces a sane minimum and reports totals.
MIN_PER_THEME = {
    "general": 200,
    "music": 500,
    "cinema": 500,
    "games": 200,
    "history": 200,
    "science": 200,
    "geography": 300,
}


def main() -> int:
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass
    errors = []
    warnings = []
    manifest = json.loads((QDIR / "manifest.json").read_text(encoding="utf-8"))
    files = manifest.get("files", [])
    if len(files) != 7:
        errors.append(f"Expected 7 theme files, got {len(files)}")

    all_ids = set()
    all_texts = {}
    total_questions = 0
    total_correct = Counter()

    for filename in files:
        path = QDIR / filename
        if not path.exists():
            errors.append(f"Missing theme file: {filename}")
            continue
        data = json.loads(path.read_text(encoding="utf-8"))
        theme_id = data.get("id")
        title = data.get("title")
        questions = data.get("questions", [])
        if not theme_id or not title:
            errors.append(f"{filename}: missing id/title")
        min_count = MIN_PER_THEME.get(theme_id)
        if min_count is None:
            errors.append(f"{filename}: unknown theme id {theme_id!r}")
        elif len(questions) < min_count:
            errors.append(f"{filename}: expected at least {min_count} questions, got {len(questions)}")

        idx_counts = Counter()
        for i, q in enumerate(questions, 1):
            where = f"{filename}#{i} ({q.get('id')})"
            qid = q.get("id", "")
            if not qid.startswith(f"{theme_id}-"):
                errors.append(f"{where}: id does not match theme {theme_id}")
            if qid in all_ids:
                errors.append(f"{where}: duplicate question id")
            all_ids.add(qid)

            text = (q.get("text") or "").strip()
            if not text:
                errors.append(f"{where}: empty text")
            key = text.lower()
            if key in all_texts:
                errors.append(f"{where}: duplicate text (also in {all_texts[key]})")
            all_texts[key] = where
            if len(text) > 170:
                warnings.append(f"{where}: long question ({len(text)} chars)")

            options = q.get("options")
            if not isinstance(options, list) or len(options) != 4:
                errors.append(f"{where}: expected 4 options")
                continue
            clean = [o.strip() for o in options]
            if any(not o for o in clean):
                errors.append(f"{where}: empty option")
            if len({o.lower() for o in clean}) != 4:
                errors.append(f"{where}: duplicate options")
            if any(len(o) > 90 for o in clean):
                warnings.append(f"{where}: long option ({max(len(o) for o in clean)} chars)")
            correct = q.get("correct")
            if not isinstance(correct, int) or not (0 <= correct < 4):
                errors.append(f"{where}: invalid correct index {correct!r}")
            else:
                idx_counts[correct] += 1
                total_correct[correct] += 1
            total_questions += 1

        print(f"{theme_id:10s} {title:18s} questions={len(questions):2d} correct={dict(sorted(idx_counts.items()))}")

    print(f"TOTAL: {total_questions} questions in {len(files)} themes; correct index distribution={dict(sorted(total_correct.items()))}")
    for w in warnings:
        print("WARN:", w)
    for e in errors:
        print("ERROR:", e)
    print("OK" if not errors else f"FAILED with {len(errors)} error(s)")
    return 0 if not errors else 1


if __name__ == "__main__":
    sys.exit(main())
