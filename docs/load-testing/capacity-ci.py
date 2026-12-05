"""Exercise an isolated, synthetic PCA exam on a loopback-only staging runner."""
import collections
import concurrent.futures
import html.parser
import http.cookiejar
import json
import math
import re
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

BASE = "http://127.0.0.1:18080"
PAPER = "/exam/p/capacity-25"
CHOICES = {str(question): (question % 5) + 1 for question in range(1, 26)}


class LoopbackOnly(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, msg, headers, new_url):
        destination = urllib.parse.urlsplit(new_url)
        if (destination.scheme, destination.netloc) != ("http", "127.0.0.1:18080"):
            raise RuntimeError("Non-loopback redirect refused")
        return super().redirect_request(request, fp, code, msg, headers, new_url)


class Token(html.parser.HTMLParser):
    def __init__(self, html):
        super().__init__()
        self.value = None
        self.feed(html)
        if not self.value:
            raise RuntimeError("Missing CSRF field in staging page")

    def handle_starttag(self, tag, attrs):
        fields = dict(attrs)
        if tag == "input" and fields.get("name") == "_csrf":
            self.value = fields.get("value")


def call(browser, path, form=None):
    if not path.startswith("/") or path.startswith("//"):
        raise RuntimeError("Invalid staging path")
    data = None if form is None else urllib.parse.urlencode(form).encode()
    request = urllib.request.Request(BASE + path, data=data)
    with browser.open(request, timeout=30) as response:
        return response.read().decode(), urllib.parse.urlsplit(response.geturl()).path


def session(students, student, finish_together):
    browser = urllib.request.build_opener(
        urllib.request.ProxyHandler({}),
        LoopbackOnly(),
        urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()),
    )
    registration = f"CAP{students:02d}{student:03d}"
    result = dict(start_ms=None, autosave_ms=[], finish_ms=None, receipt=False, errors=[])
    workspace = None
    token = None
    try:
        begin = time.monotonic()
        details, _ = call(browser, "/exam/details")
        _, location = call(browser, "/exam/details", {
            "_csrf": Token(details).value,
            "returnTo": PAPER,
            "fullName": "Synthetic Student",
            "registrationId": registration,
            "nic": f"2000{students:04d}{student:04d}",
            "email": f"{registration.lower()}@example.test",
            "batch": "2028 A/L",
            "school": "Synthetic Test School",
            "stream": "Physical Science",
            "district": "Jaffna",
        })
        if location != PAPER:
            raise RuntimeError("Synthetic student details rejected")
        exam, _ = call(browser, PAPER)
        portal, location = call(browser, PAPER + "/start", {"_csrf": Token(exam).value})
        if not re.fullmatch(r"/exam/session/[0-9]+", location):
            raise RuntimeError("Synthetic exam session was not opened")
        token = Token(portal).value
        workspace = location
        result["start_ms"] = (time.monotonic() - begin) * 1000
    except urllib.error.HTTPError as error:
        result["errors"].append(f"start-http-{error.code}")
    except (TimeoutError, urllib.error.URLError, RuntimeError) as error:
        result["errors"].append(f"start-{type(error).__name__}-{str(error)[:90]}")

    if workspace:
        for question, choice in CHOICES.items():
            begin = time.monotonic()
            try:
                body, _ = call(browser, workspace + "/answer", {
                    "_csrf": token, "question": question, "option": choice,
                })
                if json.loads(body).get("saved") is not True:
                    result["errors"].append("autosave-missing-confirmation")
                    break
                result["autosave_ms"].append((time.monotonic() - begin) * 1000)
            except urllib.error.HTTPError as error:
                result["errors"].append(f"autosave-http-{error.code}")
                break
            except (TimeoutError, urllib.error.URLError, ValueError) as error:
                result["errors"].append(f"autosave-{type(error).__name__}")
                break

    try:
        finish_together.wait(timeout=180)
    except threading.BrokenBarrierError:
        result["errors"].append("joint-finish-window-expired")

    if workspace:
        begin = time.monotonic()
        try:
            body, _ = call(browser, workspace + "/finish", {
                "_csrf": token, "snapshot": "1", **{f"q{q}": v for q, v in CHOICES.items()},
            })
            payload = json.loads(body)
            if (payload.get("status") == "SUBMITTED" and payload.get("saved") == 25
                    and payload.get("answers") == CHOICES and payload.get("redirect") == PAPER + "/result"):
                result["finish_ms"] = (time.monotonic() - begin) * 1000
                result["receipt"] = True
            else:
                result["errors"].append("finish-no-exact-receipt")
        except urllib.error.HTTPError as error:
            result["errors"].append(f"finish-http-{error.code}")
        except (TimeoutError, urllib.error.URLError, ValueError) as error:
            result["errors"].append(f"finish-{type(error).__name__}")
    return result


def timing(values):
    ordered = sorted(value for value in values if value is not None)
    if not ordered:
        return None
    return dict(
        samples=len(ordered),
        p95_ms=round(ordered[math.ceil(0.95 * len(ordered)) - 1]),
        max_ms=round(ordered[-1]),
    )


def main():
    students = int(sys.argv[1])
    if students not in (10, 20, 40):
        raise ValueError("Use the allowed synthetic cohort sizes 10, 20 or 40")
    begin = time.monotonic()
    finish_together = threading.Barrier(students)
    with concurrent.futures.ThreadPoolExecutor(max_workers=students) as pool:
        futures = [pool.submit(session, students, student, finish_together) for student in range(1, students + 1)]
        results = [future.result() for future in futures]
    autosaves = [latency for item in results for latency in item["autosave_ms"]]
    errors = collections.Counter(error for item in results for error in item["errors"])
    confirmed = sum(item["receipt"] for item in results)
    print(json.dumps(dict(
        students=students,
        valid_autosaves=len(autosaves),
        exact_submit_receipts=confirmed,
        errors=errors,
        start=timing(item["start_ms"] for item in results),
        autosave=timing(autosaves),
        finish=timing(item["finish_ms"] for item in results),
        elapsed_seconds=round(time.monotonic() - begin, 1),
    )), flush=True)
    return 0 if not errors and confirmed == students and len(autosaves) == students * 25 else 1


if __name__ == "__main__":
    sys.exit(main())
