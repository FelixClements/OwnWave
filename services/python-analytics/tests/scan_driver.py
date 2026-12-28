"""Runs real library scans for tests of the Go service, one step at a time.

The Go tests of saved releases (services/go-api-server/saved_scan_integration_test.go)
start this, because what the scan does to releases is what they are about. It
reads one JSON command per line and answers each with one line:

  {"do": "write", "path", "title", "artist", "album", "tags": {}}  a new song
  {"do": "tag", "path", "tags": {}}   change tags; null removes one
  {"do": "move", "path", "to"}
  {"do": "delete", "path"}
  {"do": "scan"}                      a scan up to its first pause
  {"do": "go"}                        on to the next pause

A scan pauses before each file and before the prune, with the file before it
committed, and answers {"at": what comes next}, or {"done": true} at its end.
The scan's own code is not changed: only the calls between its steps wait.

Usage: DATABASE_URL=… PYTHONPATH=src:tests python tests/scan_driver.py MUSIC_DIR
"""

import json
import queue
import sys
import threading
from pathlib import Path

from mutagen.flac import FLAC

import folder_importer
import library_scan
from test_releases import scan, write_song

root = Path(sys.argv[1])
pauses: "queue.Queue[dict]" = queue.Queue()
resume = threading.Semaphore(0)


def pausing(fn, name):
    def call(*args, **kwargs):
        pauses.put({"at": name(args)})
        resume.acquire()
        return fn(*args, **kwargs)

    return call


folder_importer._import_file = pausing(
    folder_importer._import_file, lambda args: str(args[1].relative_to(root.resolve()))
)
library_scan.prune_library = pausing(library_scan.prune_library, lambda args: "prune")


def run_scan() -> None:
    try:
        failed = scan(root).failed_paths
        pauses.put({"error": str(failed)} if failed else {"done": True})
    except Exception as exc:
        pauses.put({"error": repr(exc)})


def handle(cmd: dict) -> dict:
    do = cmd.pop("do")
    if do == "scan":
        threading.Thread(target=run_scan, daemon=True).start()
        return pauses.get()
    if do == "go":
        resume.release()
        return pauses.get()
    path = root / cmd["path"]
    if do == "write":
        write_song(path, cmd["title"], cmd["artist"], cmd["album"], **cmd["tags"])
    elif do == "tag":
        f = FLAC(path)
        for key, value in cmd["tags"].items():
            if value is None:
                f.pop(key, None)
            else:
                f[key] = value
        f.save()
    elif do == "move":
        to = root / cmd["to"]
        to.parent.mkdir(parents=True, exist_ok=True)
        path.rename(to)
    elif do == "delete":
        path.unlink()
    else:
        raise ValueError(do)
    return {}


for line in sys.stdin:
    try:
        answer = handle(json.loads(line))
    except Exception as exc:
        answer = {"error": repr(exc)}
    print(json.dumps(answer), flush=True)
