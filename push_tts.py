#!/usr/bin/env python3
"""Create the burmese-tts repo (if needed) and push ~/workspace/burmese-tts via Contents API."""
import base64
import json
import os
import sys
import urllib.error
import urllib.request

sys.path.insert(0, "/opt/muse/skills/custom-connector-setup/bin")
from dynamic_credentials import add_surrogate_to_request, read_json_response

OWNER = "hniyuwai29-gif"
REPO = "burmese-tts"
ROOT = os.path.expanduser("~/workspace/burmese-tts")
API = "https://api.github.com"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        raise RuntimeError("redirect refused, verify the endpoint")


def call(method, url, payload=None):
    data = json.dumps(payload).encode() if payload is not None else None
    request = urllib.request.Request(url, data=data, method=method)
    request.add_header("Accept", "application/vnd.github+json")
    request.add_header("X-GitHub-Api-Version", "2022-11-28")
    if data is not None:
        request.add_header("Content-Type", "application/json")
    add_surrogate_to_request(request, "custom.github", allowed_hosts=["api.github.com"])
    try:
        with urllib.request.build_opener(NoRedirect()).open(request, timeout=60) as r:
            return r.status, read_json_response(r)
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode() or "{}")
        except Exception:
            return e.code, {}


def ensure_repo():
    status, _ = call("GET", f"{API}/repos/{OWNER}/{REPO}")
    if status == 200:
        print("repo exists")
        return
    status, body = call("POST", f"{API}/user/repos", {
        "name": REPO, "private": False,
        "description": "Burmese Text-to-Voice Android app (Nilar/Thiha voices + voice clone sample)",
        "auto_init": False,
    })
    print("create repo:", status, body.get("message", ""))


def push():
    files = []
    for dirpath, dirs, names in os.walk(ROOT):
        dirs[:] = [d for d in dirs if d not in (".git", "build", ".gradle")]
        for n in names:
            full = os.path.join(dirpath, n)
            rel = os.path.relpath(full, ROOT)
            files.append((rel, full))
    for rel, full in sorted(files):
        with open(full, "rb") as fh:
            content = base64.b64encode(fh.read()).decode()
        payload = {"message": "Burmese TTS v1: Edge voices + clone sample recorder + CI",
                   "content": content, "branch": "main"}
        status, body = call("GET", f"{API}/repos/{OWNER}/{REPO}/contents/{rel}")
        if status == 200 and isinstance(body, dict) and body.get("sha"):
            payload["sha"] = body["sha"]
        status, body = call("PUT", f"{API}/repos/{OWNER}/{REPO}/contents/{rel}", payload)
        print(rel, status, body.get("message", "") if status >= 300 else "ok")


def runs():
    status, body = call("GET", f"{API}/repos/{OWNER}/{REPO}/actions/runs?per_page=3")
    for r in body.get("workflow_runs", []):
        print(r["id"], r["status"], r.get("conclusion"), r["html_url"])


if __name__ == "__main__":
    ensure_repo()
    if "--runs" in sys.argv:
        runs()
    else:
        push()
