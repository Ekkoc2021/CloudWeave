"""Private credentials for the allow-listed, loopback-only stage 118 smoke tests."""
import json
import os
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[2]
ISOLATED = "cw_schema_118a"
DOMAINS = {"iam", "studio", "runtime", "model", "knowledge", "tool", "evaluation"}
ONLINE = {"runtime", "model", "knowledge"}


def private(home, name):
    folder = Path(os.environ[home]).resolve(strict=True)
    path = (folder / name).resolve(strict=True)
    if folder.is_relative_to(ROOT) or path.parent != folder or not path.is_file():
        raise ValueError("Expected the private rehearsal directory outside the checkout")
    return path.read_text(encoding="utf-8-sig").strip()


def credentials():
    def unique(pairs):
        if len(dict(pairs)) != len(pairs):
            raise ValueError("Duplicate role in the rehearsal file")
        return dict(pairs)

    def read(name, expected):
        value = json.loads(private("CW_ROLE_HOME", name), object_pairs_hook=unique)
        if (not isinstance(value, dict) or set(value) != expected
                or not all(isinstance(p, str) and re.fullmatch(r"[a-zA-Z0-9_-]{32,128}", p)
                           for p in value.values())):
            raise ValueError("Unexpected rehearsal role file")
        return value

    roles = read("roles.json", DOMAINS)
    online = read("online.json", ONLINE)
    if (roles["runtime"] != online["runtime"]
            or len(set(roles.values()) | set(online.values())) != 9):
        raise ValueError("Wrong rehearsal role assignment")
    return roles, online


def observer_env(*, ledger):
    """Only pass the database identities required by each Java observer."""
    database = os.getenv("CW_REHEARSAL_DB")
    if database == "cw_schema_105final" or ledger and database in {"cw_split87", "cw_accept87"}:
        return None  # Prior supported pairs take their original environment.
    if database != ISOLATED:
        raise ValueError("Unknown rehearsal database")
    if (os.getenv("CW_SOAK") != "isolated" or os.getenv("CW_TEST_URL") != "http://127.0.0.1:58900"
            or os.getenv("CW_DB_PORT") != "58487"):
        raise ValueError("Expected the isolated gateway and loopback PostgreSQL")
    roles, online = credentials()
    system = {"SYSTEMROOT", "WINDIR", "COMSPEC", "TEMP", "TMP", "TMPDIR",
              "JAVA_HOME", "PATH", "LANG", "LC_ALL", "TZ"}
    env = {k: v for k, v in os.environ.items() if k.upper() in system}
    env.update(CW_SOAK="isolated", CW_REHEARSAL_DB=ISOLATED, CW_DB_PORT="58487")
    if ledger:
        pair = {private("CW_LEDGER_HOME", ISOLATED + suffix) for suffix in ("_m.pw", "_r.pw")}
        if (len(pair) != 2 or not all(re.fullmatch(r"[0-9a-f]{64}", value) for value in pair)
                or pair.intersection(set(roles.values()) | set(online.values()))):
            raise ValueError("Unexpected local reservation secrets")
        env.update(CW_DB_USER=ISOLATED + "_online_runtime", CW_DB_PASSWORD=online["runtime"])
    else:
        env.update(CW_DB_PASSWORD=roles["studio"], CW_ONLINE_PASSWORD=online["runtime"])
    return env
