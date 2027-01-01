#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Processes cached Wikidata SPARQL facts into question-bank fact files.

Input:  tools/.wd_raw/ with films_*, songs_*, albums_*, games_*,
        film_country_*, film_composer_* (raw SPARQL JSON, see fetch_wikidata.py)
Output: tools/data/cinema_facts.json
        tools/data/music_facts.json
        tools/data/games_facts.json

Entity labels (Russian preferred, English fallback) are resolved through the
Wikidata API and cached in tools/.wd_raw/labels.json.

Usage:
    python tools/process_wikidata.py [raw_dir]

The raw cache is not stored in the repository: run fetch_wikidata.py to
download it again from Wikidata (CC0).
"""
from __future__ import annotations

import json
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DATA_DIR = ROOT / "tools" / "data"
RAW_DIR = Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / "tools" / ".wd_raw"

API = "https://www.wikidata.org/w/api.php"
# QLever's public Wikidata endpoint (University of Freiburg). Its standard
# SPARQL 1.1 label access is used for bulk label lookups; the Wikidata API is
# only a fallback.
QLEVER = "https://qlever.dev/api/wikidata"
UA = "TaproomQuizBot/1.0 (quiz data for open-source quiz app; contact: lanetsky)"

# Canonical Russian names for continents (by Wikidata id).
CONTINENT_BY_QID = {
    "Q46": "Европа",
    "Q48": "Азия",
    "Q15": "Африка",
    "Q49": "Северная Америка",
    "Q18": "Южная Америка",
    "Q3960": "Австралия и Океания",
    "Q55643": "Австралия и Океания",
    "Q538": "Австралия и Океания",
    "Q5401": "Австралия и Океания",
}

# Not modern sovereign states (historical entities, duplicates, disputed
# entities and politically sensitive entries) – kept out of the country bank.
EXCLUDED_COUNTRY_RE = re.compile(
    r"(?i)(королевство|империя|речь посполитая|государство палестина|косово)"
)
SIGN_LANGUAGE_RE = re.compile(r"(?i)(жестов|жестовая|sign language|сурдоперевод|дактил)")
CYRILLIC_RE = re.compile(r"[А-Яа-яЁё]")

RUSSIAN_MARKERS = (
    "росси", "ссср", "совет", "russian", "soviet", "russia", "ussr",
    "рсфср", "sfsr",
)


def qid_of(uri: str) -> str:
    return uri.rsplit("/", 1)[-1] if uri else ""


def clean(text: str) -> str:
    return re.sub(r"\s+", " ", str(text or "").strip())


def load(name: str) -> list[dict]:
    path = RAW_DIR / name
    if not path.exists():
        return []
    data = json.loads(path.read_text(encoding="utf-8"))
    return data.get("results", {}).get("bindings", [])


def year_of(value: str) -> int | None:
    m = re.match(r"(\d{4})", str(value or ""))
    if not m:
        return None
    year = int(m.group(1))
    return year if 1900 <= year <= 2026 else None


# ------------------------------------------------------------------ labels

def load_cache() -> dict[str, str | None]:
    path = RAW_DIR / "labels.json"
    if path.exists():
        try:
            return json.loads(path.read_text(encoding="utf-8"))
        except Exception:
            pass
    return {}


def save_cache(cache: dict[str, str | None]) -> None:
    (RAW_DIR / "labels.json").write_text(
        json.dumps(cache, ensure_ascii=False, sort_keys=True), encoding="utf-8")


def _qlever_labels(batch: list[str]) -> dict[str, str | None] | None:
    """Fetches ru/en labels for a batch of QIDs from QLever. Returns None if
    the endpoint is unavailable so the caller can fall back to the API."""
    values = " ".join(f"wd:{q}" for q in batch)
    query = (
        "PREFIX wd: <http://www.wikidata.org/entity/>\n"
        "PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\n"
        "SELECT ?item ?label ?lang WHERE {\n"
        f"  VALUES ?item {{ {values} }}\n"
        "  ?item rdfs:label ?label .\n"
        "  BIND(LANG(?label) AS ?lang)\n"
        "}\n"
    )
    url = QLEVER + "?" + urllib.parse.urlencode({"query": query})
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "application/sparql-results+json"})
    for attempt in range(8):
        try:
            with urllib.request.urlopen(req, timeout=45) as r:
                data = json.load(r)
            rows = data.get("results", {}).get("bindings", [])
            found: dict[str, dict[str, str]] = {}
            for row in rows:
                q = qid_of(row.get("item", {}).get("value", ""))
                lang = row.get("lang", {}).get("value", "")
                if q and lang in ("ru", "en"):
                    found.setdefault(q, {})[lang] = clean(row.get("label", {}).get("value", ""))
            return {q: (found.get(q, {}).get("ru") or found.get(q, {}).get("en")) for q in batch}
        except urllib.error.HTTPError as e:
            if e.code == 429:
                # Public endpoint budget: wait a little and retry.
                time.sleep(15 + attempt * 5)
                continue
            return None
        except Exception:  # noqa: BLE001
            return None
    return None


def _wikidata_api_labels(batch: list[str]) -> dict[str, str | None] | None:
    params = urllib.parse.urlencode({
        "action": "wbgetentities",
        "ids": "|".join(batch),
        "props": "labels",
        "languages": "ru|en",
        "format": "json",
        "formatversion": "2",
    })
    req = urllib.request.Request(API + "?" + params, headers={"User-Agent": UA})
    for attempt in range(6):
        try:
            with urllib.request.urlopen(req, timeout=40) as r:
                data = json.load(r)
            entities = data.get("entities", {})
            out: dict[str, str | None] = {}
            for q in batch:
                ent = entities.get(q) or {}
                labels = ent.get("labels") or {}
                label = (labels.get("ru") or {}).get("value") or (labels.get("en") or {}).get("value")
                out[q] = clean(label) if label else None
            return out
        except urllib.error.HTTPError as e:
            if e.code == 429:
                time.sleep(8 + attempt * 6)
                continue
            return None
        except Exception:  # noqa: BLE001
            time.sleep(3 + attempt * 2)
    return None


def resolve_labels(qids: set[str], cache: dict[str, str | None]) -> None:
    missing = sorted(q for q in qids if q and q not in cache)
    for i in range(0, len(missing), 60):
        batch = missing[i:i + 50]
        result = _wikidata_api_labels(batch)
        if result is None:
            result = _qlever_labels(batch)
        if result is None:
            raise RuntimeError(f"label lookup failed for {batch[:3]}…")
        cache.update(result)
        save_cache(cache)
        time.sleep(0.7)


def has_marker(labels) -> bool:
    for value in labels:
        if value and any(marker in value.lower() for marker in RUSSIAN_MARKERS):
            return True
    return False


def label(cache: dict[str, str | None], q: str) -> str:
    value = cache.get(q) or ""
    if not value or re.fullmatch(r"Q\d+", value):
        return ""
    return value


def title_label(cache, q: str) -> str:
    value = label(cache, q)
    if value.startswith("http"):
        return ""
    return value


# ------------------------------------------------------------------- films

def collect_films(cache: dict[str, str | None]) -> list[dict]:
    films: dict[str, dict] = {}
    for path in sorted(RAW_DIR.glob("films_*.json")):
        for row in load(path.name):
            q = qid_of(row.get("film", {}).get("value", ""))
            if not q:
                continue
            item = films.setdefault(q, {"years": set(), "directors": [], "countries": [], "composers": [], "sitelinks": 0})
            rq = qid_of(row.get("director", {}).get("value", ""))
            if rq and rq not in item["directors"]:
                item["directors"].append(rq)
            y = year_of(row.get("date", {}).get("value", ""))
            if y:
                item["years"].add(y)
            try:
                item["sitelinks"] = max(item["sitelinks"], int(row.get("sitelinks", {}).get("value", 0)))
            except ValueError:
                pass
    for path in sorted(RAW_DIR.glob("film_country_*.json")):
        for row in load(path.name):
            q = qid_of(row.get("film", {}).get("value", ""))
            cq = qid_of(row.get("country", {}).get("value", ""))
            if q in films and cq and cq not in films[q]["countries"]:
                films[q]["countries"].append(cq)
    for path in sorted(RAW_DIR.glob("film_composer_*.json")):
        for row in load(path.name):
            q = qid_of(row.get("film", {}).get("value", ""))
            cq = qid_of(row.get("composer", {}).get("value", ""))
            if q in films and cq and cq not in films[q]["composers"]:
                films[q]["composers"].append(cq)

    needed = set()
    for q, item in films.items():
        needed.add(q)
        needed.update(item["directors"])
        needed.update(item["countries"])
        needed.update(item["composers"])
    resolve_labels(needed, cache)

    out = []
    for q, item in films.items():
        title = title_label(cache, q)
        if not title or len(title) > 80 or not item["years"]:
            continue
        directors = [label(cache, x) for x in item["directors"]]
        composers = [label(cache, x) for x in item["composers"]]
        countries = [label(cache, x) for x in item["countries"]]
        directors = [x for x in directors if x]
        composers = [x for x in composers if x]
        countries = [x for x in countries if x]
        if has_marker(directors + composers + countries):
            continue
        if any(len(x) > 60 for x in directors + composers + countries):
            continue
        out.append({
            "qid": q,
            "title": title,
            "year": min(item["years"]),
            "years": sorted(item["years"]),
            "directors": directors,
            "countries": countries,
            "composers": composers,
            "sitelinks": item["sitelinks"],
        })
    out.sort(key=lambda x: (x["title"], x["year"]))
    return out


# ------------------------------------------------------------------- music

def collect_music(cache: dict[str, str | None]) -> list[dict]:
    facts: dict[tuple[str, str], dict] = {}
    for kind, prefix in (("song", "songs_"), ("album", "albums_")):
        for path in sorted(RAW_DIR.glob(prefix + "*.json")):
            for row in load(path.name):
                q = qid_of(row.get("item", {}).get("value", ""))
                if not q:
                    continue
                item = facts.setdefault((kind, q), {"years": set(), "performers": [], "sitelinks": 0})
                pq = qid_of(row.get("performer", {}).get("value", ""))
                if pq and pq not in item["performers"]:
                    item["performers"].append(pq)
                y = year_of(row.get("date", {}).get("value", ""))
                if y:
                    item["years"].add(y)
                try:
                    item["sitelinks"] = max(item["sitelinks"], int(row.get("sitelinks", {}).get("value", 0)))
                except ValueError:
                    pass

    needed = set()
    for (kind, q), item in facts.items():
        needed.add(q)
        needed.update(item["performers"])
    resolve_labels(needed, cache)

    out = []
    for (kind, q), item in facts.items():
        title = title_label(cache, q)
        if not title or len(title) > 75:
            continue
        performers = [label(cache, x) for x in item["performers"]]
        performers = [x for x in performers if x]
        if not performers or any(len(x) > 60 for x in performers):
            continue
        if has_marker(performers):
            continue
        out.append({
            "qid": q,
            "kind": kind,
            "title": title,
            "year": min(item["years"]) if item["years"] else None,
            "years": sorted(item["years"]),
            "performers": performers,
            "sitelinks": item["sitelinks"],
        })
    out.sort(key=lambda x: (x["kind"], x["title"]))
    return out


# ------------------------------------------------------------------- games

def collect_games(cache: dict[str, str | None]) -> list[dict]:
    games: dict[str, dict] = {}
    for path in sorted(RAW_DIR.glob("games_*.json")):
        for row in load(path.name):
            q = qid_of(row.get("item", {}).get("value", ""))
            if not q:
                continue
            item = games.setdefault(q, {"years": set(), "developers": [], "sitelinks": 0})
            dq = qid_of(row.get("developer", {}).get("value", ""))
            if dq and dq not in item["developers"]:
                item["developers"].append(dq)
            y = year_of(row.get("date", {}).get("value", ""))
            if y:
                item["years"].add(y)
            try:
                item["sitelinks"] = max(item["sitelinks"], int(row.get("sitelinks", {}).get("value", 0)))
            except ValueError:
                pass

    needed = set()
    for q, item in games.items():
        needed.add(q)
        needed.update(item["developers"])
    resolve_labels(needed, cache)

    out = []
    for q, item in games.items():
        title = title_label(cache, q)
        if not title or len(title) > 75 or not item["years"]:
            continue
        developers = [label(cache, x) for x in item["developers"]]
        developers = [x for x in developers if x]
        if any(len(x) > 60 for x in developers):
            continue
        out.append({
            "qid": q,
            "title": title,
            "year": min(item["years"]),
            "years": sorted(item["years"]),
            "developers": developers,
            "sitelinks": item["sitelinks"],
        })
    out.sort(key=lambda x: (x["title"], x["year"]))
    return out


# ----------------------------------------------------------------- countries

def collect_countries(cache: dict[str, str | None]) -> list[dict]:
    states: dict[str, dict] = {}
    for path in sorted(RAW_DIR.glob("countries_basic_*.json")):
        for row in load(path.name):
            q = qid_of(row.get("country", {}).get("value", ""))
            if not q:
                continue
            item = states.setdefault(q, {
                "capitals": [], "continents": [], "currencies": [], "languages": [], "sitelinks": 0,
            })
            cap = qid_of(row.get("capital", {}).get("value", ""))
            if cap and cap not in item["capitals"]:
                item["capitals"].append(cap)
            cont = qid_of(row.get("continent", {}).get("value", ""))
            if cont and cont not in item["continents"]:
                item["continents"].append(cont)
            try:
                item["sitelinks"] = max(item["sitelinks"], int(row.get("sitelinks", {}).get("value", 0)))
            except ValueError:
                pass
    for path in sorted(RAW_DIR.glob("countries_currency_*.json")):
        for row in load(path.name):
            q = qid_of(row.get("country", {}).get("value", ""))
            cur = qid_of(row.get("currency", {}).get("value", ""))
            if q in states and cur and cur not in states[q]["currencies"]:
                states[q]["currencies"].append(cur)
    for path in sorted(RAW_DIR.glob("countries_language_*.json")):
        for row in load(path.name):
            q = qid_of(row.get("country", {}).get("value", ""))
            lang = qid_of(row.get("language", {}).get("value", ""))
            if q in states and lang and lang not in states[q]["languages"]:
                states[q]["languages"].append(lang)

    needed = set()
    for q, item in states.items():
        needed.add(q)
        needed.update(item["capitals"])
        needed.update(item["currencies"])
        needed.update(item["languages"])
    resolve_labels(needed, cache)

    out = []
    for q, item in states.items():
        name = title_label(cache, q)
        if not name or item["sitelinks"] < 20 or EXCLUDED_COUNTRY_RE.search(name):
            continue
        capitals = list(dict.fromkeys(x for x in (label(cache, c) for c in item["capitals"]) if x))
        currencies = list(dict.fromkeys(x for x in (label(cache, c) for c in item["currencies"]) if x))
        languages = []
        for lq in item["languages"]:
            value = label(cache, lq)
            if not value or not CYRILLIC_RE.search(value) or SIGN_LANGUAGE_RE.search(value):
                continue
            # Skip language families in plural ("нуристанские языки") — they
            # are not a single official language.
            if value.lower().endswith("языки"):
                continue
            if value not in languages:
                languages.append(value)
        continents = []
        for cq in item["continents"]:
            cname = CONTINENT_BY_QID.get(cq)
            if cname and cname not in continents:
                continents.append(cname)
        out.append({
            "qid": q,
            "name": name,
            "capitals": capitals,
            "continents": continents,
            "currencies": currencies,
            "languages": languages,
            "sitelinks": item["sitelinks"],
        })
    out.sort(key=lambda x: x["name"])
    return out


def main() -> None:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    cache = load_cache()
    films = collect_films(cache)
    music = collect_music(cache)
    games = collect_games(cache)
    countries = collect_countries(cache) if list(RAW_DIR.glob("countries_basic_*.json")) else []
    if countries:
        (DATA_DIR / "countries_world.json").write_text(
            json.dumps(countries, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    (DATA_DIR / "cinema_facts.json").write_text(
        json.dumps(films, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    (DATA_DIR / "music_facts.json").write_text(
        json.dumps(music, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    (DATA_DIR / "games_facts.json").write_text(
        json.dumps(games, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    raw = list(RAW_DIR.glob("*.json"))
    print(f"raw files: {len(raw)}")
    print(f"films: {len(films)}")
    print(f"music: {len(music)} (songs={sum(1 for m in music if m['kind']=='song')}, "
          f"albums={sum(1 for m in music if m['kind']=='album')})")
    print(f"games: {len(games)}")
    print(f"countries: {len(countries)}")


if __name__ == "__main__":
    main()
