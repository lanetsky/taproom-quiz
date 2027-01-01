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
MIN_GAME_SITELINKS = 30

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


def load_curated(theme_id: str) -> tuple[dict, list[dict]]:
    """Returns the base curated theme file plus all question batches from
    tools/curated/extra/<theme_id>_*.json (extra batches are optional)."""
    base = json.loads((CURATED_DIR / f"{theme_id}.json").read_text(encoding="utf-8"))
    questions = list(base["questions"])
    extra_dir = CURATED_DIR / "extra"
    if extra_dir.is_dir():
        for path in sorted(extra_dir.glob(f"{theme_id}_*.json")):
            data = json.loads(path.read_text(encoding="utf-8"))
            questions.extend(data.get("questions", []))
    return base, questions


class ThemeBuilder:
    def __init__(self, theme_id: str, base: dict, questions: list[dict], all_used_texts: set[str]):
        self.theme_id = theme_id
        self.id = base["id"]
        self.title = base["title"]
        self.questions: list[dict] = list(questions)
        self.ids = {q["id"] for q in self.questions}
        # Shared set of every question text (curated from all themes + already
        # generated ones), so generated questions never duplicate anything.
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


def add_geography_world(builder: ThemeBuilder):
    """Questions about all sovereign states from countries_world.json:
    currencies and official languages for every country, plus capitals and
    continents for countries that were not covered by the original 129-country
    list. Countries already covered or mentioned in hand-written questions
    are skipped to avoid near-duplicates."""
    path = DATA_DIR / "countries_world.json"
    if not path.exists():
        print("countries_world.json not found, skipping world country facts")
        return
    facts = json.loads(path.read_text(encoding="utf-8"))
    old = json.loads((DATA_DIR / "countries.json").read_text(encoding="utf-8"))
    old_names = {normalize(c["name"]) for c in old}
    old_capitals = {normalize(c["capital"]) for c in old}
    curated_norms = [normalize(q["text"]) for q in builder.questions]

    def mentioned_in_curated(*names: str) -> bool:
        for nm in names:
            n = normalize(nm)
            if len(n) >= 4 and any(n in t for t in curated_norms):
                return True
        return False

    capital_counts: Counter[str] = Counter()
    for f in facts:
        for c in f.get("capitals", []):
            capital_counts[normalize(c)] += 1

    capitals_pool = list(dict.fromkeys(c for f in facts for c in f.get("capitals", [])))
    countries_pool = list(dict.fromkeys(f["name"] for f in facts))
    currencies_pool = list(dict.fromkeys(c for f in facts for c in f.get("currencies", [])))
    languages_pool = list(dict.fromkeys(l for f in facts for l in f.get("languages", [])))

    def pick(pool: list[str], correct: str) -> list[str]:
        candidates = [x for x in pool if normalize(x) != normalize(correct)]
        rng.shuffle(candidates)
        return candidates[:3]

    used = 0
    for f in facts:
        name, qid = f["name"], str(f["qid"]).lower()
        if not name or not qid or len(name) > 60:
            continue
        capitals = [c for c in f.get("capitals", []) if c and len(c) <= 60]
        continents = [c for c in f.get("continents", []) if c in CONTINENTS]
        currencies = [c for c in f.get("currencies", []) if c and len(c) <= 50]
        languages = [l for l in f.get("languages", []) if l and len(l) <= 50]
        is_old = normalize(name) in old_names or any(normalize(c) in old_capitals for c in capitals)

        added_here = False
        if len(capitals) == 1 and not is_old:
            capital = capitals[0]
            if not mentioned_in_curated(name):
                if builder.add(
                    f"geography-world-{qid}-capital",
                    f"Какой город является столицей государства {name}?",
                    capital,
                    pick(capitals_pool, capital),
                ):
                    added_here = True
            if capital_counts[normalize(capital)] == 1 and normalize(capital) not in old_capitals \
                    and not mentioned_in_curated(capital):
                if builder.add(
                    f"geography-world-{qid}-capital-reverse",
                    f"Столицей какого государства является город {capital}?",
                    name,
                    pick(countries_pool, name),
                ):
                    added_here = True
        if len(continents) == 1 and not is_old and not mentioned_in_curated(name):
            others = [c for c in CONTINENTS if c != continents[0]]
            rng.shuffle(others)
            if builder.add(
                f"geography-world-{qid}-continent",
                f"В какой части света находится государство {name}?",
                continents[0],
                others[:3],
            ):
                added_here = True
        if len(currencies) == 1 and not mentioned_in_curated(name):
            if builder.add(
                f"geography-world-{qid}-currency",
                f"Какая валюта используется в государстве {name}?",
                currencies[0],
                pick(currencies_pool, currencies[0]),
            ):
                added_here = True
        if len(languages) == 1 and not mentioned_in_curated(name):
            if builder.add(
                f"geography-world-{qid}-language",
                f"Какой язык является официальным в государстве {name}?",
                languages[0],
                pick(languages_pool, languages[0]),
            ):
                added_here = True
        if added_here:
            used += 1
    print(f"geography: world countries={len(facts)}, countries with generated questions={used}")


# ------------------------------------------------------------------ science


def add_science(builder: ThemeBuilder):
    elements = json.loads((DATA_DIR / "elements.json").read_text(encoding="utf-8"))
    symbols = [e["symbol"] for e in elements]
    names = [e["name"] for e in elements]

    def pick(pool: list[str], correct: str) -> list[str]:
        candidates = [x for x in dict.fromkeys(pool) if normalize(x) != normalize(correct)]
        rng.shuffle(candidates)
        return candidates[:3]

    # Science should be about physics, astronomy, biology, chemistry, math,
    # geology and especially inventions/technology, not reciting Mendeleev's
    # table. Generated periodic-table questions (name -> symbol) are limited
    # to 20 widely known elements; the rest of the science bank is hand-written.
    # Generated questions that exactly repeat a hand-written one are skipped by
    # the builder's text check.
    element_numbers = {1, 2, 6, 7, 8, 11, 13, 14, 15, 16, 17, 19, 20, 26, 29, 47, 79, 80, 82, 92}
    for e in elements:
        number, symbol, name = e["number"], e["symbol"], e["name"]
        if number not in element_numbers:
            continue
        builder.add(
            f"science-element-{number:03d}-symbol",
            f"Какой химический символ соответствует элементу {name}?",
            symbol,
            pick(symbols, symbol),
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

        # A film is skipped for a given generated question type when a
        # hand-written (or earlier generated) question about the same film
        # already covers that aspect — e.g. a plot question about a film must
        # not suppress its generated year/director/country questions.
        title_pattern = re.compile(rf"(?<!\w){re.escape(normalize(title))}(?!\w)")
        mentions = [t for t in builder.used_texts if title_pattern.search(t)]

        def aspect_covered(pattern: str) -> bool:
            aspect = re.compile(pattern)
            return any(aspect.search(t) for t in mentions)

        year_covered = aspect_covered(r"год|вышел|вышла|вышло|вышедш|премьер")
        director_covered = aspect_covered(r"режисс|снял|сняла|поставил")
        composer_covered = aspect_covered(r"композитор|музык|саундтрек|партитур")
        country_covered = aspect_covered(r"стран")

        added_here = False

        # Wikidata may list several release dates (festival premiere, different
        # countries). Only ask for the year when there is exactly one; otherwise
        # keep the year out of the crew questions to avoid ambiguity.
        all_years = sorted(set(f.get("years") or [year]))
        unique_year = len(all_years) == 1
        year_label = str(all_years[0])
        year_suffix = f" ({year_label})" if unique_year else ""

        # Release year (nearby years as distractors).
        if unique_year and not year_covered:
            years = [str(y) for y in range(max(1900, year - 6), min(2026, year + 6) + 1) if y != year]
            if len(years) >= 3:
                distractors = rng.sample(years, 3)
                if builder.add(f"cinema-wd-{qid}-year", f"В каком году вышел фильм «{title}»?", year_label, distractors):
                    added_here = True

        if len(f["directors"]) == 1 and len(director_pool) >= 4 and not director_covered:
            if builder.add(
                f"cinema-wd-{qid}-director",
                f"Кто режиссёр фильма «{title}»{year_suffix}?",
                f["directors"][0],
                pick(director_pool, f["directors"][0]),
            ):
                added_here = True

        if len(f["composers"]) == 1 and len(composer_pool) >= 4 and not composer_covered:
            if builder.add(
                f"cinema-wd-{qid}-composer",
                f"Кто написал музыку к фильму «{title}»{year_suffix}?",
                f["composers"][0],
                pick(composer_pool, f["composers"][0]),
            ):
                added_here = True

        if len(f["countries"]) == 1 and len(country_pool) >= 4 and not country_covered:
            if builder.add(
                f"cinema-wd-{qid}-country",
                f"В какой стране был снят фильм «{title}»{year_suffix}?",
                f["countries"][0],
                pick(country_pool, f["countries"][0]),
            ):
                added_here = True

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

    # Year questions always name the performer(s): «…песня «X» (исполнитель — Y)?»,
    # «…альбом «X» (исполнители — Y и Z)?». A few Wikidata performer lists mix
    # in session musicians, cover artists or remix guests, so those specific
    # songs/albums get a curated credit instead of the raw list.
    artist_overrides = {
        "q274911": "сборник, различные исполнители",
        "q56379599": "исполнители — Брэдли Купер и Леди Гага",
        "q279991": "исполнители — Фредди Меркьюри и Монсерат Кабалье",
        "q598116": "исполнитель — Боб Дилан",
        "q15125228": "исполнители — Леди Гага и Тони Беннетт",
        "q586972": "исполнители — Deep Purple, Малкольм Арнольд и Королевский филармонический оркестр",
        "q738179": "исполнитель — Майли Сайрус",
        "q201940": "исполнитель — Led Zeppelin",
        "q90599924": "исполнитель — Дуа Липа",
        "q25562": "исполнитель — Бруно Марс",
        "q3291936": "исполнитель — Кэт Стивенс",
        "q634180": "исполнитель — Шули Натан",
        "q112039704": "исполнители — Рахул Сиплигундж и Каала Бхайрава",
    }

    def artist_names(fact: dict) -> list[str]:
        return [
            p for p in fact["performers"]
            if normalize(p) not in ("различные исполнители", "various artists")
        ]

    def artist_phrase(fact: dict) -> str:
        if fact["qid"] in artist_overrides:
            return artist_overrides[fact["qid"]]
        names = artist_names(fact)
        if not names:
            return ""
        if len(names) == 1:
            return f"исполнитель — {names[0]}"
        if len(names) == 2:
            return f"исполнители — {names[0]} и {names[1]}"
        if len(names) == 3:
            return f"исполнители — {names[0]}, {names[1]} и {names[2]}"
        return "исполнители — " + ", ".join(names[:-1]) + " и " + names[-1]

    def year_question(base: str, fact: dict) -> str:
        phrase = artist_phrase(fact)
        if not phrase:
            return base + "?"
        full = f"{base} ({phrase})?"
        if len(full) <= 170:
            return full
        if fact["qid"] not in artist_overrides:
            names = artist_names(fact)
            if len(names) > 2:
                short = f"{base} (исполнители — {names[0]}, {names[1]} и др.)?"
                if len(short) <= 170:
                    return short
        return base + "?"

    used = 0
    for f in cleaned:
        kind, title, year, qid = f["kind"], f["title"], f["year"], f["qid"]
        if title_counts[(kind, normalize(title))] != 1:
            continue
        if any(re.search(rf"(?<!\w){re.escape(normalize(title))}(?!\w)", normalize(q["text"])) for q in builder.questions):
            continue

        added_here = False
        if kind == "song":
            year_text = year_question(f"В каком году вышла песня «{title}»", f)
            performer_text = f"Кто исполнил песню «{title}»?"
            year_id = f"music-wd-{qid}-year"
            performer_id = f"music-wd-{qid}-performer"
            year_label = "вышла"
        else:
            year_text = year_question(f"В каком году вышел альбом «{title}»", f)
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
    # Load curated questions (base file + extra batches), dropping exact
    # duplicates across all themes and batches (first occurrence wins).
    all_used_texts: set[str] = set()
    all_ids: set[str] = set()
    prepared: dict[str, tuple[dict, list[dict]]] = {}
    for theme in THEMES:
        base, questions = load_curated(theme)
        kept: list[dict] = []
        skipped = 0
        for q in questions:
            norm = normalize(q.get("text", ""))
            qid = q.get("id", "")
            if not norm or not qid or norm in all_used_texts or qid in all_ids:
                skipped += 1
                continue
            kept.append(q)
            all_used_texts.add(norm)
            all_ids.add(qid)
        if skipped:
            print(f"{theme}: skipped {skipped} duplicate curated questions")
        prepared[theme] = (base, kept)
    curated_texts = set(all_used_texts)

    builders: dict[str, ThemeBuilder] = {}
    for theme in THEMES:
        base, kept = prepared[theme]
        builders[theme] = ThemeBuilder(theme, base, kept, curated_texts)

    add_geography(builders["geography"])
    add_geography_world(builders["geography"])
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
