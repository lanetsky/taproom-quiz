# -*- coding: utf-8 -*-
"""Fetches worldwide cinema, music and video game facts from Wikidata.

Uses the Wikidata Query Service v2 endpoint (QLever-backed, standard
SPARQL 1.1): https://query-next.wikidata.org/sparql

The queries fetch only entity ids, dates and sitelink counts (fast).
Human-readable Russian/English labels are resolved separately by
process_wikidata.py through the regular Wikidata API.

Writes raw responses to tools/.wd_raw/ (ignored by git).
Run from the repository root:
    python tools/fetch_wikidata.py [films songs albums film_country film_composer games]

Data source: Wikidata (CC0). Queries are cached on disk, so the script can
be re-run to resume an interrupted fetch; already downloaded files are skipped.
"""
import json
import sys
import time
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

OUT = Path(__file__).resolve().parent / ".wd_raw"
OUT.mkdir(parents=True, exist_ok=True)
UA = "TaproomQuizBot/1.0 (quiz data for open-source quiz app; contact: lanetsky)"
# Public Wikidata SPARQL endpoints (QLever-backed). The Wikidata-hosted v2
# endpoint is tried first; the University of Freiburg QLever mirror is the
# fallback when the former is unreachable.
ENDPOINTS = [
    "https://qlever.dev/api/wikidata",
    "https://query-next.wikidata.org/sparql",
]

PREFIXES = """
PREFIX wdt: <http://www.wikidata.org/prop/direct/>
PREFIX wd: <http://www.wikidata.org/entity/>
PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>
PREFIX wikibase: <http://wikiba.se/ontology#>
"""

# Five-year windows keep each query small and fast.
FILM_PERIODS = [(y, y + 5) for y in range(1950, 2025, 5)] + [(2025, 2027)]
MUSIC_PERIODS = [(y, y + 5) for y in range(1950, 2025, 5)] + [(2025, 2027)]
GAME_PERIODS = [(y, y + 5) for y in range(1970, 2025, 5)] + [(2025, 2027)]
FILM_CREW_PERIODS = [(y, y + 10) for y in range(1950, 2020, 10)] + [(2020, 2027)]

DATE_FILTER = 'FILTER(?date >= "{start}-01-01T00:00:00Z"^^xsd:dateTime && ?date < "{end}-01-01T00:00:00Z"^^xsd:dateTime)'

FILM_Q = PREFIXES + """
SELECT ?film ?director ?date ?sitelinks WHERE {{
  ?film wdt:P57 ?director; wdt:P577 ?date; wikibase:sitelinks ?sitelinks.
  """ + DATE_FILTER + """
  FILTER(?sitelinks >= 30)
}}
ORDER BY DESC(?sitelinks) LIMIT 260
"""

FILM_COUNTRY_Q = PREFIXES + """
SELECT ?film ?country WHERE {{
  ?film wdt:P57 ?director; wdt:P577 ?date; wdt:P495 ?country; wikibase:sitelinks ?sitelinks.
  """ + DATE_FILTER + """
  FILTER(?sitelinks >= 25)
}}
LIMIT 800
"""

FILM_COMPOSER_Q = PREFIXES + """
SELECT ?film ?composer WHERE {{
  ?film wdt:P57 ?director; wdt:P577 ?date; wdt:P86 ?composer; wikibase:sitelinks ?sitelinks.
  """ + DATE_FILTER + """
  FILTER(?sitelinks >= 25)
}}
LIMIT 800
"""

SONG_Q = PREFIXES + """
SELECT ?item ?performer ?date ?sitelinks WHERE {{
  VALUES ?type {{ wd:Q7366 wd:Q134556 }}
  ?item wdt:P31 ?type; wdt:P175 ?performer; wdt:P577 ?date; wikibase:sitelinks ?sitelinks.
  """ + DATE_FILTER + """
  FILTER(?sitelinks >= 15)
}}
ORDER BY DESC(?sitelinks) LIMIT 320
"""

ALBUM_Q = PREFIXES + """
SELECT ?item ?performer ?date ?sitelinks WHERE {{
  VALUES ?type {{ wd:Q482994 wd:Q208569 }}
  ?item wdt:P31 ?type; wdt:P175 ?performer; wdt:P577 ?date; wikibase:sitelinks ?sitelinks.
  """ + DATE_FILTER + """
  FILTER(?sitelinks >= 15)
}}
ORDER BY DESC(?sitelinks) LIMIT 320
"""

GAME_Q = PREFIXES + """
SELECT ?item ?developer ?date ?sitelinks WHERE {{
  ?item wdt:P31/wdt:P279* wd:Q7889; wdt:P178 ?developer; wdt:P577 ?date; wikibase:sitelinks ?sitelinks.
  """ + DATE_FILTER + """
  FILTER(?sitelinks >= 30)
}}
ORDER BY DESC(?sitelinks) LIMIT 260
"""

# Sovereign states: basic facts (capital, continent), currencies and languages
# are fetched in three lightweight queries (one OPTIONAL join family each).
COUNTRY_Q = PREFIXES + """
SELECT ?country ?capital ?continent ?sitelinks WHERE {
  ?country wdt:P31 wd:Q3624078; wikibase:sitelinks ?sitelinks.
  FILTER(?sitelinks >= 20)
  OPTIONAL { ?country wdt:P36 ?capital }
  OPTIONAL { ?country wdt:P30 ?continent }
}
ORDER BY DESC(?sitelinks) LIMIT 4000
"""

COUNTRY_CURRENCY_Q = PREFIXES + """
SELECT ?country ?currency WHERE {
  ?country wdt:P31 wd:Q3624078; wdt:P38 ?currency.
}
LIMIT 4000
"""

COUNTRY_LANGUAGE_Q = PREFIXES + """
SELECT ?country ?language WHERE {
  ?country wdt:P31 wd:Q3624078; wdt:P37 ?language.
}
LIMIT 4000
"""


def build_tasks():
    tasks = [
        ("countries_basic", COUNTRY_Q, 0, 0),
        ("countries_currency", COUNTRY_CURRENCY_Q, 0, 0),
        ("countries_language", COUNTRY_LANGUAGE_Q, 0, 0),
    ]
    for start, end in MUSIC_PERIODS:
        tasks.append(("songs", SONG_Q, start, end))
        tasks.append(("albums", ALBUM_Q, start, end))
    for start, end in FILM_CREW_PERIODS:
        tasks.append(("film_country", FILM_COUNTRY_Q, start, end))
        tasks.append(("film_composer", FILM_COMPOSER_Q, start, end))
    for start, end in GAME_PERIODS:
        tasks.append(("games", GAME_Q, start, end))
    for start, end in FILM_PERIODS:
        tasks.append(("films", FILM_Q, start, end))
    return tasks


def fetch_one(kind, template, start, end):
    name = f"{kind}_{start}_{end}"
    path = OUT / f"{name}.json"
    if path.exists() and path.stat().st_size > 10:
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            if "results" in data:
                return name, len(data["results"]["bindings"]), "cached"
        except Exception:
            pass
    query = template.format(start=start, end=end) if "{start}" in template else template
    last = None
    for attempt in range(3):
        endpoint = ENDPOINTS[attempt % len(ENDPOINTS)]
        url = endpoint + "?" + urllib.parse.urlencode({"query": query})
        t0 = time.time()
        try:
            req = urllib.request.Request(
                url,
                headers={"User-Agent": UA, "Accept": "application/sparql-results+json"})
            with urllib.request.urlopen(req, timeout=60) as r:
                raw = r.read()
            data = json.loads(raw)
            if "results" not in data:
                raise ValueError(f"unexpected response: {raw[:200]!r}")
            path.write_bytes(raw)
            return name, len(data["results"]["bindings"]), f"{time.time()-t0:.1f}s"
        except Exception as e:
            last = f"{type(e).__name__}: {e} @ {endpoint}"
            time.sleep(2 + attempt * 3)
    return name, -1, last


def main():
    wanted = set(sys.argv[1:]) or None
    tasks = [t for t in build_tasks() if wanted is None or t[0] in wanted]
    with ThreadPoolExecutor(max_workers=2) as pool:
        futures = {pool.submit(fetch_one, *t): t for t in tasks}
        for fut in as_completed(futures):
            kind, _template, start, end = futures[fut]
            name, count, info = fut.result()
            print(f"{name}: rows={count} ({info})", flush=True)


if __name__ == "__main__":
    main()
