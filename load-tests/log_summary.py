"""Groups the app's ERROR and WARN log lines (ECS JSON, one per line) read from stdin.

    docker compose logs app --no-log-prefix | python load-tests/log_summary.py

Prints "count  level  logger | message | exception: exception message", most frequent first.
UUIDs and user ids are replaced so that lines differing only by id are counted together.
"""
import collections
import json
import re
import sys

UUID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
USER = re.compile(r"(user) [^ ,:]+")


def clean(text):
    return USER.sub(r"\1 <id>", UUID.sub("<uuid>", text or ""))[:160]


counts = collections.Counter()
for line in sys.stdin:
    try:
        entry = json.loads(line)
    except ValueError:
        continue
    level = entry.get("log", {}).get("level")
    if level not in ("ERROR", "WARN"):
        continue
    error = entry.get("error") or {}
    key = f"{level:5}  {entry['log'].get('logger', '').rsplit('.', 1)[-1]} | {clean(entry.get('message'))}"
    if error:
        key += f" | {error.get('type', '').rsplit('.', 1)[-1]}: {clean(error.get('message'))}"
    counts[key] += 1

sys.stdout.reconfigure(encoding="utf-8")
for key, n in counts.most_common():
    print(f"{n:6}  {key}")
