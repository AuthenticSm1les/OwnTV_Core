# Custom sports leagues and feeds

OwnTV bundles its ESPN league catalogue in `SportsCatalog`, plus built-in definitions for
competitions ESPN does not carry (Algerian **Ligue 1 Mobilis** via TheSportsDB, **Coupe d'Algérie**
and **Supercoupe d'Algérie** for guide matching/custom feeds).

Settings → Sports → **Custom leagues** lets a profile add or override league definitions and
import/export them as JSON. Custom leagues are stored in that profile's `SportsConfig` (so they
travel in backups and local sync) and are resolved everywhere the bundled catalogue is: scores,
calendar, tables, team pages, reminders and guide/channel matching.

## League definition

```json
{
  "version": 1,
  "leagues": [
    {
      "sport": "SOCCER",
      "slug": "dz.cup",
      "name": "Coupe d'Algérie",
      "abbreviation": "Coupe d'Algérie",
      "country": "DZ",
      "table": false,
      "nameMatches": true,
      "aliases": ["Algerian Cup", "Coupe Nationale", "كأس الجزائر", "كأس الجمهورية"],
      "feed": "JSON",
      "feedRef": "https://example.org/coupe-algerie.json"
    }
  ]
}
```

* `sport`: one of `SOCCER`, `BASKETBALL`, `TENNIS`, `CRICKET`, `RACING`, `HOCKEY`, `FOOTBALL`,
  `MMA`, `BASEBALL`, `GOLF`, `RUGBY`, `RUGBY_LEAGUE`, `AUSSIE_RULES`, `VOLLEYBALL`, `LACROSSE`.
* `slug`: letters, digits, `.`, `_`, `-`; unique within the sport. The league key is
  `<sport path>/<slug>` (e.g. `soccer/dz.cup`).
* `country`: optional ISO 3166-1 alpha-2 code.
* `table`: false for knockout cups.
* `nameMatches`: false when the name alone is too generic for guide matching; aliases still match.
* `aliases`: alternate names/spellings used for guide and likely-channel matching (Arabic and
  French included; Arabic alef/ya/ta-marbuta and diacritics are folded when matching).
* `feed` / `feedRef`:
  * `ESPN`: `slug` is ESPN's league slug (e.g. `eng.1`); `feedRef` is ignored.
  * `THESPORTSDB`: `feedRef` is the numeric TheSportsDB league id (e.g. `4753` for Algerian
    Ligue 1 Mobilis). The public test key is used; fixtures, results, table and teams are read
    from TheSportsDB.
  * `JSON`: `feedRef` is an `https://` (or `http://`) URL for the custom fixture feed below.
  * `NONE`: no fixture fetch (guide matching only, or a placeholder for a feed added later).

Deleting a custom league that overrides a built-in key restores the built-in definition.

## Custom JSON fixture feed schema

The URL is fetched with a plain `GET` and must return a JSON object. All fields except `matches`
are optional; malformed entries are skipped.

```json
{
  "seasonStart": "2026-08-01T00:00:00Z",
  "matches": [
    {
      "id": "match-1",
      "home": {"id": "139278", "name": "CR Belouizdad", "shortName": "CRB"},
      "away": {"id": "139282", "name": "CS Constantine", "shortName": "CSC"},
      "start": "2026-12-30T19:00:00Z",
      "state": "PRE",
      "score": {"home": 0, "away": 0},
      "venue": "Stade 5 Juillet 1962",
      "broadcasts": ["El Heddaf TV"]
    }
  ],
  "standings": [
    {
      "rank": 1,
      "team": {"id": "139283", "name": "MC Alger", "shortName": "MCA"},
      "played": 11, "won": 8, "drawn": 2, "lost": 1,
      "goalsFor": 19, "goalsAgainst": 7, "points": 26
    }
  ],
  "teams": [
    {"id": "139283", "name": "MC Alger", "shortName": "MCA", "abbreviation": "MCA"}
  ]
}
```

* `start`: ISO-8601 date-time with `Z` or an offset. Naive local date-times are read as UTC.
* `state`: `PRE`, `IN`, `POST`, `POSTPONED` or `CANCELLED`; if omitted, a score implies `POST`,
  otherwise `PRE`.
* `score`: integer goals/points; `null` or omitted while not played.
* `standings`: `rank`, `team`, `played`, `won`, `drawn`, `lost`, `goalsFor`, `goalsAgainst`,
  `points` (optionally `difference`, `note`).
* `teams`: `id`, `name`, optional `shortName`, `abbreviation`, `location`, `logo`.
* A feed may be a full-season snapshot: the app filters it by UTC day/month for day views and the
  calendar.

See `algeria-catalogue.json` and `algeria-coupe-feed.example.json` for ready-to-edit examples.
