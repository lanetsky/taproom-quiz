#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Builds the final question bank from curated questions and structured facts.

Sources:
  tools/curated/<theme>.json   - hand-written questions (kept as-is)
  tools/data/countries.json    - country / capital / part of the world
  tools/data/elements.json     - periodic table (Russian names)
  tools/data/cinema_facts.json - worldwide films (Wikidata facts, processed)
  tools/data/music_facts.json  - worldwide songs and albums (Wikidata facts)

Output:
  app/src/main/assets/questions/<theme>.json

Generated IDs are stable (they depend on the fact, not on ordering), so the
"already asked" history stays valid when the bank is extended later.

Run from the repository root:
    python tools/build_question_bank.py
"""
from __future__ import annotations

import json
import random
import re
from collections import Counter, defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CURATED_DIR = ROOT / "tools" / "curated"
DATA_DIR = ROOT / "tools" / "data"
OUT_DIR = ROOT / "app" / "src" / "main" / "assets" / "questions"

THEMES = ["general", "music", "cinema", "games", "history", "science", "geography"]
LETTERS = None  # options are plain strings; correct index is stored

CONTINENTS = [
    "Европа",
    "Азия",
    "Африка",
    "Северная Америка",
    "Южная Америка",
    "Австралия и Океания",
]

RUSSIAN_MARKERS = [
    "росси", "ссср", "soviet", "russian", "ussr", "совет", "russia",
]

STOP_TITLES = {
    "", "фильм", "film", "альбом", "album", "песня", "song", "single", "сингл",
    "саундтрек", "soundtrack", "ep", "demo",
}

# Notability gates: only world-famous films, songs and albums make it into
# the bank. Sitelinks = number of Wikipedia language editions; requiring a
# Russian Wikipedia article (Cyrillic label) keeps the questions recognizable
# for the Russian-speaking audience.
MIN_FILM_SITELINKS = 45
MIN_SONG_SITELINKS = 22
MIN_ALBUM_SITELINKS = 24
MIN_GAME_SITELINKS = 35

# Compilations, soundtracks and remix records make poor "guess the album"
# questions (and often share generic titles), so they are left out even when
# well-known.
JUNK_MUSIC_TITLE_RE = re.compile(
    r"(?i)(soundtrack|саундтрек|motion picture|music from|greatest hits|best of|"
    r"the ultimate|ultimate collection|collection|anthology|remix|remixes|"
    r"live at|live in|unplugged|karaoke|tribute|compilation|сборник|"
    r"missundaztooder|hits\b|complete)"
)

CYRILLIC_RE = re.compile(r"[А-Яа-яЁё]")

rng = random.Random(20270107)


def has_cyrillic(text: str) -> bool:
    return bool(CYRILLIC_RE.search(str(text or "")))


def normalize(text: str) -> str:
    text = text.lower().replace("ё", "е")
    text = re.sub(r"[^\w\s]", " ", text)
    return re.sub(r"\s+", " ", text).strip()


def has_russian_marker(values) -> bool:
    for value in values or []:
        low = str(value).lower()
        if any(marker in low for marker in RUSSIAN_MARKERS):
            return True
    return False


def clean_label(text: str) -> str:
    text = str(text or "").strip()
    # Remove common Wikipedia disambiguation suffixes.
    text = re.sub(r"\s*\((?:фильм|film|мультфильм|песня|song|альбом|album|сингл|single|телефильм)[^)]*\)\s*$", "", text, flags=re.I)
    return re.sub(r"\s+", " ", text).strip()


def shuffle_options(correct: str, distractors: list[str]) -> tuple[list[str], int]:
    options = [correct] + distractors
    rng.shuffle(options)
    return options, options.index(correct)


class ThemeBuilder:
    def __init__(self, theme_id: str, all_used_texts: set[str]):
        self.theme_id = theme_id
        self.curated_path = CURATED_DIR / f"{theme_id}.json"
        data = json.loads(self.curated_path.read_text(encoding="utf-8"))
        self.id = data["id"]
        self.title = data["title"]
        self.questions: list[dict] = list(data["questions"])
        self.ids = {q["id"] for q in self.questions}
        self.used_texts = all_used_texts
        self.used_texts.update(normalize(q["text"]) for q in self.questions)
        self.added = 0

    def add(self, qid: str, text: str, correct: str, distractors: list[str]) -> bool:
        if qid in self.ids:
            return False
        norm_text = normalize(text)
        if norm_text in self.used_texts:
            return False
        clean_distractors = []
        seen = {normalize(correct)}
        for d in distractors:
            nd = normalize(str(d))
            if not nd or nd in seen:
                continue
            seen.add(nd)
            clean_distractors.append(str(d))
        if not correct or not str(correct).strip() or len(clean_distractors) < 3:
            return False
        options, index = shuffle_options(str(correct), clean_distractors[:3])
        self.questions.append({"id": qid, "text": text, "options": options, "correct": index})
        self.ids.add(qid)
        self.used_texts.add(norm_text)
        self.added += 1
        return True

    def save(self):
        payload = {"id": self.id, "title": self.title, "questions": self.questions}
        text = "{\n"
        text += f'  "id": {json.dumps(payload["id"], ensure_ascii=False)},\n'
        text += f'  "title": {json.dumps(payload["title"], ensure_ascii=False)},\n'
        text += '  "questions": [\n'
        rows = [
            "    " + json.dumps(q, ensure_ascii=False)
            for q in payload["questions"]
        ]
        text += ",\n".join(rows) + "\n  ]\n}\n"
        (OUT_DIR / f"{self.theme_id}.json").write_text(text, encoding="utf-8")


# ---------------------------------------------------------------- geography


def add_geography(builder: ThemeBuilder):
    countries = json.loads((DATA_DIR / "countries.json").read_text(encoding="utf-8"))
    by_continent: dict[str, list[dict]] = defaultdict(list)
    for c in countries:
        if c.get("continent"):
            by_continuent = by_continent[c["continent"]]
            by_continuent.append(c)

    all_capitals = [c["capital"] for c in countries]
    all_countries = [c["name"] for c in countries]

    def pick_distractors(pool: list[str], correct: str, count: int = 3) -> list[str]:
        candidates = [x for x in dict.fromkeys(pool) if normalize(x) != normalize(correct)]
        rng.shuffle(candidates)
        return candidates[:count]

    for idx, c in enumerate(countries, start=1):
        name, capital, continent = c["name"], c["capital"], c.get("continent")
        if not c.get("skipCapital"):
            same = [x["capital"] for x in by_continent.get(continent, [])] if continent else []
            pool = same + all_capitals
            builder.add(
                f"geography-country-{idx:03d}-capital",
                f"Какой город является столицей государства {name}?",
                capital,
                pick_distractors(pool, capital),
            )
            same_countries = [x["name"] for x in by_continent.get(continent, [])] if continent else []
            pool_countries = same_countries + all_countries
            builder.add(
                f"geography-country-{idx:03d}-capital-reverse",
                f"Столицей какого государства является город {capital}?",
                name,
                pick_distractors(pool_countries, name),
            )
        if continent and not c.get("skipContinent"):
            other_continents = [x for x in CONTINENTS if x != continent]
            rng.shuffle(other_continents)
            builder.add(
                f"geography-country-{idx:03d}-continent",
                f"В какой части света находится государство {name}?",
                continent,
                other_continents[:3],
            )


# ------------------------------------------------------------------ science


def add_science(builder: ThemeBuilder):
    elements = json.loads((DATA_DIR / "elements.json").read_text(encoding="utf-8"))
    symbols = [e["symbol"] for e in elements]
    names = [e["name"] for e in elements]

    def pick(pool: list[str], correct: str) -> list[str]:
        candidates = [x for x in dict.fromkeys(pool) if normalize(x) != normalize(correct)]
        rng.shuffle(candidates)
        return candidates[:3]

    for e in elements:
        number, symbol, name = e["number"], e["symbol"], e["name"]
        builder.add(
            f"science-element-{number:03d}-symbol",
            f"Какой химический символ соответствует элементу {name}?",
            symbol,
            pick(symbols, symbol),
        )
        # Exact duplicates of existing questions (e.g. Fe, Au, O) are skipped by text.
        builder.add(
            f"science-element-{number:03d}-name",
            f"Какой химический элемент обозначается символом {symbol}?",
            name,
            pick(names, name),
        )


# ------------------------------------------------------------------- cinema


def add_cinema(builder: ThemeBuilder):
    path = DATA_DIR / "cinema_facts.json"
    if not path.exists():
        print("cinema_facts.json not found, skipping generated cinema facts")
        return
    facts = json.loads(path.read_text(encoding="utf-8"))

    # Clean, filter and de-duplicate titles.
    cleaned = []
    for fact in facts:
        title = clean_label(fact.get("title", ""))
        year = fact.get("year")
        if not title or normalize(title) in STOP_TITLES:
            continue
        if len(title) > 70 or not isinstance(year, int) or not (1900 <= year <= 2026):
            continue
        sitelinks = fact.get("sitelinks") or 0
        if sitelinks < MIN_FILM_SITELINKS:
            continue
        if not has_cyrillic(title):
            # No Russian Wikipedia article -> not recognizable enough.
            continue
        directors = [clean_label(x) for x in fact.get("directors", []) if clean_label(x) and has_cyrillic(x)]
        composers = [clean_label(x) for x in fact.get("composers", []) if clean_label(x) and has_cyrillic(x)]
        countries = [clean_label(x) for x in fact.get("countries", []) if clean_label(x)]
        if has_russian_marker(directors + composers + countries):
            continue
        if any(len(x) > 48 for x in directors + composers + countries):
            continue
        cleaned.append({
            "qid": fact.get("qid", ""),
            "title": title,
            "year": year,
            "years": sorted(set(fact.get("years") or [year])),
            "directors": directors,
            "composers": composers,
            "countries": countries,
            "sitelinks": sitelinks,
        })

    title_counts = Counter(normalize(f["title"]) for f in cleaned)
    director_pool = list(dict.fromkeys(d for f in cleaned for d in f["directors"]))
    composer_pool = list(dict.fromkeys(c for f in cleaned for c in f["composers"]))
    country_pool = list(dict.fromkeys(c for f in cleaned for c in f["countries"]))

    def pick(pool: list[str], correct: str) -> list[str]:
        candidates = [x for x in pool if normalize(x) != normalize(correct)]
        rng.shuffle(candidates)
        return candidates[:3]

    used = 0
    for f in cleaned:
        title, year, qid = f["title"], f["year"], str(f["qid"]).lower()
        if not qid:
            continue
        if title_counts[normalize(title)] != 1:
            continue

        # Skip films already covered by hand-written questions.
        if any(re.search(rf"(?<!\w){re.escape(normalize(title))}(?!\w)", normalize(q["text"])) for q in builder.questions):
            continue

        added_here = False

        # Wikidata may list several release dates (festival premiere, different
        # countries). Only ask for the year when there is exactly one; otherwise
        # keep the year out of the crew questions to avoid ambiguity.
        all_years = sorted(set(f.get("years") or [year]))
        unique_year = len(all_years) == 1
        year_label = str(all_years[0])
        year_suffix = f" ({year_label})" if unique_year else ""

        # Release year (nearby years as distractors).
        if unique_year:
            years = [str(y) for y in range(max(1900, year - 6), min(2026, year + 6) + 1) if y != year]
            if len(years) >= 3:
                distractors = rng.sample(years, 3)
                if builder.add(f"cinema-wd-{qid}-year", f"В каком году вышел фильм «{title}»?", year_label, distractors):
                    added_here = True

        if len(f["directors"]) == 1 and len(director_pool) >= 4:
            builder.add(
                f"cinema-wd-{qid}-director",
                f"Кто режиссёр фильма «{title}»{year_suffix}?",
                f["directors"][0],
                pick(director_pool, f["directors"][0]),
            )

        if len(f["composers"]) == 1 and len(composer_pool) >= 4:
            builder.add(
                f"cinema-wd-{qid}-composer",
                f"Кто написал музыку к фильму «{title}»{year_suffix}?",
                f["composers"][0],
                pick(composer_pool, f["composers"][0]),
            )

        if len(f["countries"]) == 1 and len(country_pool) >= 4:
            builder.add(
                f"cinema-wd-{qid}-country",
                f"В какой стране был снят фильм «{title}»{year_suffix}?",
                f["countries"][0],
                pick(country_pool, f["countries"][0]),
            )

        if added_here:
            used += 1
    print(f"cinema: facts={len(cleaned)}, films with generated questions={used}")


# -------------------------------------------------------------------- music


def add_music(builder: ThemeBuilder):
    path = DATA_DIR / "music_facts.json"
    if not path.exists():
        print("music_facts.json not found, skipping generated music facts")
        return
    facts = json.loads(path.read_text(encoding="utf-8"))

    cleaned = []
    for fact in facts:
        kind = fact.get("kind")
        title = clean_label(fact.get("title", ""))
        year = fact.get("year")
        if kind not in ("song", "album") or not title or normalize(title) in STOP_TITLES:
            continue
        if len(title) > 65 or JUNK_MUSIC_TITLE_RE.search(title):
            continue
        if year is not None and (not isinstance(year, int) or not (1900 <= year <= 2026)):
            year = None
        sitelinks = fact.get("sitelinks") or 0
        min_sitelinks = MIN_SONG_SITELINKS if kind == "song" else MIN_ALBUM_SITELINKS
        if sitelinks < min_sitelinks:
            continue
        performers = [clean_label(x) for x in fact.get("performers", []) if clean_label(x) and has_cyrillic(x)]
        countries = [clean_label(x) for x in fact.get("countries", []) if clean_label(x)]
        if not performers or any(len(x) > 48 for x in performers):
            continue
        if has_russian_marker(performers + countries):
            continue
        if not str(fact.get("qid", "")).strip():
            continue
        cleaned.append({
            "qid": str(fact["qid"]).lower(),
            "kind": kind,
            "title": title,
            "year": year,
            "years": sorted(set(fact.get("years") or ([year] if year is not None else []))),
            "performers": performers,
            "countries": countries,
            "sitelinks": sitelinks,
        })

    title_counts = Counter((f["kind"], normalize(f["title"])) for f in cleaned)
    performer_pools = {
        kind: list(dict.fromkeys(p for f in cleaned if f["kind"] == kind for p in f["performers"]))
        for kind in ("song", "album")
    }

    def pick(kind: str, correct: str) -> list[str]:
        candidates = [x for x in performer_pools[kind] if normalize(x) != normalize(correct)]
        rng.shuffle(candidates)
        return candidates[:3]

    used = 0
    for f in cleaned:
        kind, title, year, qid = f["kind"], f["title"], f["year"], f["qid"]
        if title_counts[(kind, normalize(title))] != 1:
            continue
        if any(re.search(rf"(?<!\w){re.escape(normalize(title))}(?!\w)", normalize(q["text"])) for q in builder.questions):
            continue

        added_here = False
        if kind == "song":
            year_text = f"В каком году вышла песня «{title}»?"
            performer_text = f"Кто исполнил песню «{title}»?"
            year_id = f"music-wd-{qid}-year"
            performer_id = f"music-wd-{qid}-performer"
            year_label = "вышла"
        else:
            year_text = f"В каком году вышел альбом «{title}»?"
            performer_text = f"Кто выпустил альбом «{title}»?"
            year_id = f"music-wd-{qid}-year"
            performer_id = f"music-wd-{qid}-performer"
            year_label = "вышел"

        # Several dates (single vs album, re-release) make the year ambiguous;
        # only ask for the year when Wikidata has exactly one valid date.
        all_years = f["years"]
        if year is not None and len(all_years) == 1:
            years = [str(y) for y in range(max(1900, year - 6), min(2026, year + 6) + 1) if y != year]
            if len(years) >= 3:
                if builder.add(year_id, year_text, str(year), rng.sample(years, 3)):
                    added_here = True
        if len(f["performers"]) == 1 and len(performer_pools[kind]) >= 4:
            if builder.add(performer_id, performer_text, f["performers"][0], pick(kind, f["performers"][0])):
                added_here = True
        if added_here:
            used += 1
    print(f"music: facts={len(cleaned)}, items with generated questions={used}")


# -------------------------------------------------------------------- games


def add_games(builder: ThemeBuilder):
    path = DATA_DIR / "games_facts.json"
    if not path.exists():
        print("games_facts.json not found, skipping generated game facts")
        return
    facts = json.loads(path.read_text(encoding="utf-8"))

    cleaned = []
    for fact in facts:
        title = clean_label(fact.get("title", ""))
        year = fact.get("year")
        if not title or normalize(title) in STOP_TITLES or len(title) > 65:
            continue
        if not isinstance(year, int) or not (1970 <= year <= 2026):
            continue
        if (fact.get("sitelinks") or 0) < MIN_GAME_SITELINKS:
            continue
        # Game titles are often Latin (Minecraft, GTA, Pac-Man), so the
        # Russian-Wikipedia check is the sitelinks threshold above, not the
        # alphabet of the title.
        developers = [
            clean_label(x) for x in fact.get("developers", [])
            if clean_label(x)
            and not clean_label(x).startswith("http")
            and not re.fullmatch(r"Q\d+", clean_label(x))
        ]
        if any(len(x) > 48 for x in developers):
            continue
        cleaned.append({
            "qid": str(fact.get("qid", "")).lower(),
            "title": title,
            "year": year,
            "years": sorted(set(fact.get("years") or [year])),
            "developers": developers,
        })

    title_counts = Counter(normalize(f["title"]) for f in cleaned)
    developer_pool = list(dict.fromkeys(d for f in cleaned for d in f["developers"]))

    def pick(correct: str) -> list[str]:
        candidates = [x for x in developer_pool if normalize(x) != normalize(correct)]
        rng.shuffle(candidates)
        return candidates[:3]

    used = 0
    for f in cleaned:
        title, year, qid = f["title"], f["year"], f["qid"]
        if not qid or title_counts[normalize(title)] != 1:
            continue
        if any(re.search(rf"(?<!\w){re.escape(normalize(title))}(?!\w)", normalize(q["text"])) for q in builder.questions):
            continue

        added_here = False
        all_years = f["years"]
        years = [str(y) for y in range(max(1970, year - 5), min(2026, year + 5) + 1) if y != year]
        if len(all_years) == 1 and len(years) >= 3:
            if builder.add(
                f"games-wd-{qid}-year",
                f"В каком году вышла видеоигра «{title}»?",
                str(year),
                rng.sample(years, 3),
            ):
                added_here = True

        if len(f["developers"]) == 1 and len(developer_pool) >= 4:
            if builder.add(
                f"games-wd-{qid}-developer",
                f"Какая студия разработала игру «{title}»?",
                f["developers"][0],
                pick(f["developers"][0]),
            ):
                added_here = True

        if added_here:
            used += 1
    print(f"games: facts={len(cleaned)}, games with generated questions={used}")


def main():
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    all_used_texts: set[str] = set()
    builders: dict[str, ThemeBuilder] = {}
    # First reserve every curated question text so generated questions never
    # duplicate a hand-written one from any theme.
    for theme in THEMES:
        data = json.loads((CURATED_DIR / f"{theme}.json").read_text(encoding="utf-8"))
        for q in data["questions"]:
            all_used_texts.add(normalize(q["text"]))

    for theme in THEMES:
        builders[theme] = ThemeBuilder(theme, all_used_texts)

    add_geography(builders["geography"])
    add_science(builders["science"])
    add_cinema(builders["cinema"])
    add_music(builders["music"])
    add_games(builders["games"])

    total = 0
    for theme in THEMES:
        b = builders[theme]
        b.save()
        total += len(b.questions)
        print(f"{theme:10s} curated={len(b.questions) - b.added:4d} generated={b.added:4d} total={len(b.questions):4d}")
    print(f"TOTAL questions: {total}")


if __name__ == "__main__":
    main()
