#!/usr/bin/env python3
"""Journey scripts (CORE1): each journey, end to end, with no person. Standard library only.

    python3 scripts/journeys.py INSTANCE_JSON REPOSITORY_ROOT WORKSPACE

Runs against a seeded demo instance (scripts/demo-instance.py): the packaged service, its own database login and a
real PostgreSQL. Every step uses the public HTTP API as a named person would, and every JSON answer is checked against
the published contract (docs/http-api.openapi.json). A failure names the journey and the step.

A journey whose capabilities are not built yet is reported as PENDING with the tracker items it waits for. It is
never reported as passed.
"""
import hashlib
import http.client
import io
import json
import re
import sys
import urllib.parse
import uuid
import zipfile
from pathlib import Path

SUMMARY, ROOT, WORKSPACE = json.loads(Path(sys.argv[1]).read_text()), Path(sys.argv[2]), Path(sys.argv[3])
BASE = urllib.parse.urlsplit(SUMMARY["url"])
PEOPLE = {p["key"]: p for p in SUMMARY["people"]}
RUN = uuid.uuid4().hex[:8]


class StepFailure(Exception):
    pass


def require(condition, message):
    if not condition:
        raise StepFailure(message)


# ---------- the published contract ----------
class Contract:
    """Checks an answer against the response schema the contract gives for that route and status.

    It understands the JSON Schema words the contract uses and refuses any other, so a constraint is never skipped
    in silence.
    """
    KNOWN = {"$ref", "type", "enum", "properties", "required", "additionalProperties", "items", "anyOf", "oneOf", "allOf", "format",
             "minimum", "maximum", "minLength", "maxLength", "minItems", "maxItems", "pattern", "description", "default", "title", "example", "const"}
    UUID = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    WHEN = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?Z$")

    def __init__(self, path):
        self.document = json.loads(Path(path).read_text())
        self.checked = {}

    def resolve(self, schema):
        while "$ref" in schema:
            node = self.document
            for part in schema["$ref"].removeprefix("#/").split("/"):
                node = node[part]
            schema = node
        return schema

    def problems(self, schema, value, where="$"):
        schema = self.resolve(schema)
        unknown = set(schema) - self.KNOWN
        if unknown:
            return [f"{where}: the contract uses {sorted(unknown)}, which this checker does not understand"]
        found = []
        for word in ("anyOf", "oneOf"):
            if word in schema:
                attempts = [self.problems(s, value, where) for s in schema[word]]
                matches = sum(1 for a in attempts if not a)
                if matches == 0:
                    # Say why the nearest alternative does not fit, so the difference can be found.
                    nearest = min(attempts, key=len)
                    found.append(f"{where}: fits none of the {len(attempts)} alternatives; nearest: " + "; ".join(nearest[:3]))
                elif word == "oneOf" and matches != 1:
                    found.append(f"{where}: fits {matches} alternatives where exactly one is allowed")
        for part in schema.get("allOf", []):
            found += self.problems(part, value, where)
        if "const" in schema and value != schema["const"]:
            found.append(f"{where}: is not {schema['const']!r}")
        if "enum" in schema and value not in schema["enum"]:
            found.append(f"{where}: {value!r} is not one of {schema['enum']}")
        if "type" in schema:
            kinds = schema["type"] if isinstance(schema["type"], list) else [schema["type"]]
            actual = ("null" if value is None else "boolean" if isinstance(value, bool) else "integer" if isinstance(value, int) else
                      "number" if isinstance(value, float) else "string" if isinstance(value, str) else "array" if isinstance(value, list) else "object")
            if actual not in kinds and not (actual == "integer" and "number" in kinds):
                return found + [f"{where}: is {actual}, expected {' or '.join(kinds)}"]
        if isinstance(value, str):
            if schema.get("format") == "uuid" and not self.UUID.match(value):
                found.append(f"{where}: {value!r} is not a UUID")
            if schema.get("format") == "date-time" and not self.WHEN.match(value):
                found.append(f"{where}: {value!r} is not a UTC date-time")
            if len(value) < schema.get("minLength", 0) or len(value) > schema.get("maxLength", len(value)):
                found.append(f"{where}: length {len(value)} is outside the stated bounds")
            if "pattern" in schema and not re.search(schema["pattern"], value):
                found.append(f"{where}: does not match {schema['pattern']}")
        if isinstance(value, (int, float)) and not isinstance(value, bool):
            if value < schema.get("minimum", value) or value > schema.get("maximum", value):
                found.append(f"{where}: {value} is outside the stated bounds")
        if isinstance(value, list):
            if len(value) < schema.get("minItems", 0) or len(value) > schema.get("maxItems", len(value)):
                found.append(f"{where}: {len(value)} items is outside the stated bounds")
            for i, item in enumerate(value):
                found += self.problems(schema.get("items", {}), item, f"{where}[{i}]")
        if isinstance(value, dict):
            properties, extra = schema.get("properties", {}), schema.get("additionalProperties", True)
            for name in schema.get("required", []):
                if name not in value:
                    found.append(f"{where}: lacks {name}")
            for name, item in value.items():
                if name in properties:
                    found += self.problems(properties[name], item, f"{where}.{name}")
                elif extra is False:
                    found.append(f"{where}: has {name}, which the contract does not allow")
                elif isinstance(extra, dict):
                    found += self.problems(extra, item, f"{where}.{name}")
        return found

    def check(self, method, route, status, body):
        operation = self.document["paths"].get(route, {}).get(method.lower())
        require(operation is not None, f"{method} {route} is not in the published contract")
        response = operation["responses"].get(str(status))
        require(response is not None, f"{method} {route} answered {status}, which the contract does not list")
        schema = self.resolve(response).get("content", {}).get("application/json", {}).get("schema")
        if schema is not None:
            found = self.problems(schema, body)
            require(not found, f"{method} {route} {status} breaks the contract: " + "; ".join(found[:4]))
        self.checked[f"{method} {route}"] = self.checked.get(f"{method} {route}", 0) + 1


CONTRACT = Contract(ROOT / "docs/http-api.openapi.json")


# ---------- requests ----------
def connection():
    return http.client.HTTPConnection(BASE.hostname, BASE.port, timeout=120)


def call(person, method, route, *, query=None, body=None, raw=None, key=None, expect=None, **names):
    """One request as `person`. `route` is the contract's path with {names}; a JSON answer is checked against it."""
    path = route.format(**{k: urllib.parse.quote(str(v), safe="") for k, v in names.items()})
    if query:
        path += "?" + urllib.parse.urlencode(query)
    headers = {"Authorization": "Bearer " + PEOPLE[person]["token"]}
    data = raw
    if body is not None:
        data, headers["Content-Type"] = json.dumps(body).encode(), "application/json"
    elif raw is not None:
        headers["Content-Type"] = "application/octet-stream"
    if key:
        headers["Idempotency-Key"] = key
    link = connection()
    try:
        link.request(method, path, body=data, headers=headers)
        answer = link.getresponse()
        status, received, answered = answer.status, answer.read(), {k.lower(): v for k, v in answer.getheaders()}
    finally:
        link.close()
    parsed = None
    if answered.get("content-type", "").startswith("application/json"):
        parsed = json.loads(received)
        CONTRACT.check(method, route, status, parsed)
    if expect is not None:
        require(status == expect, f"{person}: {method} {path} answered {status}, expected {expect}: {received[:200]!r}")
    return status, parsed if parsed is not None else received, answered


def hidden(person, route, **names):
    """The uniform answer: nothing here, or nothing you may see."""
    status, body, _ = call(person, "GET", route, **names)
    require(status == 404 and body == {"error": "not_found"}, f"{person}: GET {route} {names} answered {status} {body!r:.120}, expected the uniform 404")


def found(person, words):
    _, page, _ = call(person, "GET", "/v1/search", query={"q": words, "limit": 100}, expect=200)
    require(page["next"] is None, "a search for a test word ran to a second page")
    return {(e["dataset"], e["release"]): e for e in page["items"]}


def shares(person):
    _, page, _ = call(person, "GET", "/v1/me/shares", query={"limit": 100}, expect=200)
    return {(e["dataset"], e["release"]): e for e in page["items"]}


# ---------- running ----------
RESULTS = []


def journey(name, steps):
    for number, (title, step) in enumerate(steps, 1):
        try:
            detail = step()
        except StepFailure as failure:
            print(f'FAIL {name}, step {number} of {len(steps)} "{title}": {failure}')
            RESULTS.append((name, "failed"))
            return
        except Exception as error:  # a broken connection or an unexpected answer is a failed step, with its cause
            print(f'FAIL {name}, step {number} of {len(steps)} "{title}": {type(error).__name__}: {error}')
            RESULTS.append((name, "failed"))
            return
        print(f"PASS {name} {number}/{len(steps)}: {title}" + (f" ({detail})" if detail else ""))
    RESULTS.append((name, "passed"))


def pending(name, waits_for):
    print(f"PENDING {name}: {waits_for}")
    RESULTS.append((name, "pending"))


# ---------- Share: a steward shares one release with a person in another lab, and takes it back ----------
def share_journey():
    first, second = SUMMARY["labs"]
    steward, recipient = first["lead"], second["members"][0]
    study = first["datasets"][1]           # closed to everyone but its steward
    dataset, label = study["id"], study["label"]
    state = {}

    def nothing_before():
        require(not any(d == dataset for d, _ in shares(recipient)), "the dataset was already shared")
        require(not any(d == dataset for d, _ in found(recipient, label)), "the recipient already finds the dataset")
        hidden(recipient, "/v1/datasets/{dataset}/releases/{release}", dataset=dataset, release=study["head"])
        hidden(recipient, "/v1/datasets/{dataset}", dataset=dataset)

    def larger_release():
        # A file large enough that a download cannot finish before the steward acts.
        size = 48 * 1024 * 1024
        block = hashlib.sha256(RUN.encode()).digest() * 32768          # 1 MiB
        data = block * (size // len(block))
        name = "sourcedata/journey/acquisition-log.bin"
        _, begun, _ = call(steward, "POST", "/v1/datasets/{dataset}/uploads", dataset=dataset, key="journey-upload-" + RUN, expect=201,
                           body={"base": study["head"], "replace": [], "files": [{"path": name, "size": len(data), "sha256": hashlib.sha256(data).hexdigest()}]})
        call(steward, "PUT", "/v1/uploads/{operation}/file", operation=begun["id"], query={"path": name}, raw=data, expect=204)
        _, preview, _ = call(steward, "POST", "/v1/uploads/{operation}/preview", operation=begun["id"], expect=200)
        require(preview["candidate"]["assessment"]["admissible"], "the larger release was not admissible")
        _, receipt, _ = call(steward, "POST", "/v1/uploads/{operation}/accept", operation=begun["id"], expect=200)
        state["shared"], state["large"], state["size"] = receipt["ref"]["release"], name, len(data)
        return f"{size // (1024 * 1024)} MiB added"

    def grant():
        body = {"recipient": PEOPLE[recipient]["principal"], "release": state["shared"], "actions": ["Discover", "ReadMetadata", "ReadContent"]}
        _, made, _ = call(steward, "POST", "/v1/datasets/{dataset}/grants", dataset=dataset, body=body, key="journey-grant-" + RUN, expect=201)
        _, again, _ = call(steward, "POST", "/v1/datasets/{dataset}/grants", dataset=dataset, body=body, key="journey-grant-" + RUN, expect=201)
        require(again["id"] == made["id"], "repeating the request issued a second grant")
        state["grant"] = made["id"]

    def recipient_finds_it():
        listed = shares(recipient).get((dataset, state["shared"]))
        require(listed is not None and listed["label"] == label, f"the share is not in the recipient's list: {shares(recipient)}")
        entry = found(recipient, label).get((dataset, state["shared"]))
        require(entry is not None and entry["access"] == "content" and entry["project"] is None and entry["lab"] is None,
                f"search did not show the shared release alone: {entry}")

    def download_verifies():
        status, archive, headers = call(recipient, "GET", "/v1/datasets/{dataset}/releases/{release}/archive", dataset=dataset, release=state["shared"])
        require(status == 200, f"the archive answered {status}")
        _, release, _ = call(recipient, "GET", "/v1/datasets/{dataset}/releases/{release}", dataset=dataset, release=state["shared"], expect=200)
        require(headers["x-sanctity-manifest"] == release["manifest"], "the archive names another manifest")
        with zipfile.ZipFile(io.BytesIO(archive)) as unpacked:
            names = [n for n in unpacked.namelist() if not n.endswith("/")]
            sums = dict(line.split("  ", 1)[::-1] for line in unpacked.read("SHA256SUMS.txt").decode().splitlines())
            files = [n for n in names if n != "SHA256SUMS.txt"]
            require(sorted(files) == sorted(sums), "the checksum list and the archive's files differ")
            require(len(files) == int(headers["x-sanctity-files"]) == sum(1 for e in release["entries"] if e["kind"] == "file"),
                    "the archive does not hold every file of the release")
            for name in files:
                require(hashlib.sha256(unpacked.read(name)).hexdigest() == sums[name], f"{name} does not match its checksum")
            root = files[0].split("/", 1)[0]
            _, single, _ = call(recipient, "GET", "/v1/datasets/{dataset}/releases/{release}/file", dataset=dataset, release=state["shared"],
                                query={"path": "dataset_description.json"}, expect=200)
            require(unpacked.read(root + "/dataset_description.json") == single, "a file in the archive differs from the same file read alone")
        state["archive"] = len(archive)
        return f"{len(files)} files, every checksum matches"

    def later_release_invisible():
        _, text, _ = call(steward, "GET", "/v1/datasets/{dataset}/releases/{release}/file", dataset=dataset, release=state["shared"],
                          query={"path": "dataset_description.json"}, expect=200)
        described = json.loads(text)
        word = "Journeyword" + RUN
        described["Name"] = described.get("Name", "Study") + " " + word
        _, preview, _ = call(steward, "POST", "/v1/datasets/{dataset}/releases/{release}/corrections", dataset=dataset, release=state["shared"],
                             body={"path": "dataset_description.json", "text": json.dumps(described, indent=2) + "\n", "reason": "Journey: a later release"})
        require(preview["candidate"]["assessment"]["admissible"], "the later release was not admissible")
        _, receipt, _ = call(steward, "POST", "/v1/candidates/{candidate}/accept", candidate=preview["candidate"]["id"], key="journey-accept-" + RUN, expect=200)
        later = receipt["ref"]["release"]
        require(later != state["shared"], "accepting the correction did not make a new release")
        # The steward finds the new word. The recipient holds the earlier release and learns nothing of the later one.
        require((dataset, None) in found(steward, word), "the steward does not find the later release's title")
        require(not found(recipient, word), "the recipient finds a word that exists only in the later release")
        for route in ("/v1/datasets/{dataset}/releases/{release}", "/v1/datasets/{dataset}/releases/{release}/catalog", "/v1/datasets/{dataset}/releases/{release}/archive"):
            hidden(recipient, route, dataset=dataset, release=later)
        hidden(recipient, "/v1/datasets/{dataset}", dataset=dataset)
        require(set(k for k in shares(recipient) if k[0] == dataset) == {(dataset, state["shared"])}, "the recipient's shares changed")
        _, record, _ = call(recipient, "GET", "/v1/datasets/{dataset}/releases/{release}/catalog", dataset=dataset, release=state["shared"], expect=200)
        require(word not in json.dumps(record), "the shared release's record shows the later title")

    def steward_sees_why():
        _, listing, _ = call(steward, "GET", "/v1/datasets/{dataset}/grants", dataset=dataset, expect=200)
        mine = [g for g in listing["grants"] if g["id"] == state["grant"]]
        require(len(mine) == 1 and mine[0]["recipient"] == PEOPLE[recipient]["principal"] and mine[0]["release"] == state["shared"] and
                mine[0]["state"] == "active" and mine[0]["actions"] == ["Discover", "ReadContent", "ReadMetadata"], f"the grant list does not show the share: {mine}")
        _, why, _ = call(steward, "GET", "/v1/datasets/{dataset}/access", dataset=dataset, expect=200,
                         query={"principal": PEOPLE[recipient]["principal"], "permission": "ReadContent", "release": state["shared"]})
        require(why["allowed"] and any(b["kind"] == "grant" and b["id"] == state["grant"] for b in why["bases"]), f"the explanation does not name the grant: {why}")
        hidden(recipient, "/v1/datasets/{dataset}/grants", dataset=dataset)

    def revocation():
        # The recipient starts a download and stops reading. The steward revokes. The rest must not arrive.
        link = connection()
        try:
            link.request("GET", f"/v1/datasets/{dataset}/releases/{state['shared']}/archive", headers={"Authorization": "Bearer " + PEOPLE[recipient]["token"]})
            answer = link.getresponse()
            require(answer.status == 200, f"the second download answered {answer.status}")
            received = len(answer.read(64 * 1024))
            call(steward, "DELETE", "/v1/datasets/{dataset}/grants/{grant}", dataset=dataset, grant=state["grant"], expect=204)
            try:
                while True:
                    chunk = answer.read(1024 * 1024)
                    if not chunk:
                        break
                    received += len(chunk)
            except (http.client.HTTPException, OSError):
                pass
        finally:
            link.close()
        require(received < state["archive"], f"the whole archive ({received} bytes) arrived after the grant was revoked")
        hidden(recipient, "/v1/datasets/{dataset}/releases/{release}", dataset=dataset, release=state["shared"])
        hidden(recipient, "/v1/datasets/{dataset}/releases/{release}/archive", dataset=dataset, release=state["shared"])
        hidden(recipient, "/v1/datasets/{dataset}/releases/{release}/catalog", dataset=dataset, release=state["shared"])
        require(not any(d == dataset for d, _ in shares(recipient)), "the revoked share is still listed")
        require(not any(d == dataset for d, _ in found(recipient, label)), "the recipient still finds the dataset")
        _, listing, _ = call(steward, "GET", "/v1/datasets/{dataset}/grants", dataset=dataset, expect=200)
        require([g["state"] for g in listing["grants"] if g["id"] == state["grant"]] == ["revoked"], "the steward's list does not show the grant as revoked")
        return f"the download stopped after {received // 1024} KiB of {state['archive'] // 1024}"

    journey("share", [
        ("before sharing, the recipient sees nothing of the study", nothing_before),
        ("the steward adds a large file, making the release to be shared", larger_release),
        ("the steward shares that one release, with discovery; a repeat issues nothing new", grant),
        ("the recipient sees it under shared with me and finds it by name", recipient_finds_it),
        ("the recipient downloads the whole release and every checksum verifies", download_verifies),
        ("a later release stays invisible to the recipient", later_release_invisible),
        ("the steward's grant list and explanation account for the access", steward_sees_why),
        ("revocation stops a download in progress and every later read", revocation),
    ])


# ---------- See: find a study and read what it says about itself ----------
def see_journey():
    first, second = SUMMARY["labs"]
    reader = second["lead"]
    behavioural = next(d for d in second["datasets"] if "face-behavioural" in d["fixture"])
    archive = next(d for d in second["datasets"] if "archive-conformance" in d["fixture"])

    def search_finds_only_what_is_visible():
        hit = found(reader, "wakeman henson").get((behavioural["id"], None))
        require(hit is not None and hit["kind"] == "bids" and hit["access"] == "content", f"the study was not found by its authors: {hit}")
        hit = found(reader, "fictional lab records").get((archive["id"], None))
        require(hit is not None and hit["kind"] == "archive" and "Fictional lab records" in (hit["excerpt"] or ""), f"the archive was not found by its description: {hit}")
        mine = {d["id"] for d in second["datasets"]} | {d for d, _ in shares(reader)}
        probes = ["", "study", "face", "eeg", "pilot", "calibration"] + [d["label"] for d in first["datasets"]]
        for words in probes:
            strangers = [d for d, _ in found(reader, words) if d not in mine]
            require(not strangers, f"searching {words!r} showed datasets the reader may not discover: {strangers}")
        return f"{len(probes)} probes showed nothing outside the reader's own studies and shares"

    def record_says_what_the_study_says():
        _, record, _ = call(reader, "GET", "/v1/datasets/{dataset}/releases/{release}/catalog", dataset=behavioural["id"], release=behavioural["head"], expect=200)
        require(record["kind"] == "bids" and record["title"] == "Face processing MEEG dataset with HED annotation" and record["license"] == "CC0" and
                record["creators"][:2] == ["Daniel G. Wakeman", "Richard N Henson"] and "10.18112/openneuro.ds003645.v2.0.2" in record["identifiers"],
                f"the record differs from the study's own descriptor: {record}")
        _, record, _ = call(reader, "GET", "/v1/datasets/{dataset}/releases/{release}/catalog", dataset=archive["id"], release=archive["head"], expect=200)
        require(record == {"kind": "archive", "title": "Face study protocol archive", "description": "Fictional lab records for the Sanctity demonstration.",
                           "descriptionFrom": "archive_description.json", "creators": [], "keywords": [], "dataTypes": [], "license": "CC0-1.0", "identifiers": []},
                f"the archive's record differs from its descriptor: {record}")

    def coverage_by_data_type():
        _, release, _ = call(reader, "GET", "/v1/datasets/{dataset}/releases/{release}", dataset=archive["id"], release=archive["head"], expect=200)
        levels = {(g["group"], g["level"]): g["files"] for g in release["levels"]["summary"]}
        require(levels == {("archive", "preserved"): 2, ("dataset", "assessed"): 1}, f"the archive's coverage is {levels}")
        _, release, _ = call(reader, "GET", "/v1/datasets/{dataset}/releases/{release}", dataset=behavioural["id"], release=behavioural["head"], expect=200)
        levels = {(g["group"], g["level"]): g["files"] for g in release["levels"]["summary"]}
        require(levels.get(("beh", "assessed"), 0) >= 1, f"the behavioural study's coverage is {levels}")
        return "an archive kept as received; behavioural files assessed"

    journey("see", [
        ("a search by words from the description finds the study and nothing the reader may not see", search_finds_only_what_is_visible),
        ("the catalog record says what the study says about itself", record_says_what_the_study_says),
        ("coverage is reported by data type", coverage_by_data_type),
    ])
    pending("see, further steps", "coverage by participant and a variable query wait for SEE5 and SEE7")


share_journey()
see_journey()
pending("bring in", "the XNAT stub, conversion and staged import wait for IN2, IN3 and IN4")
pending("open", "readiness, the package, the publication record and the Neurobagel record wait for OPEN1 to OPEN4")

(WORKSPACE / "journeys.json").write_text(json.dumps({"run": RUN, "results": RESULTS, "contractChecks": CONTRACT.checked}, indent=2) + "\n")
print(f"Contract: {sum(CONTRACT.checked.values())} answers checked across {len(CONTRACT.checked)} routes")
failed = [name for name, outcome in RESULTS if outcome == "failed"]
print("Journeys: " + ", ".join(f"{name} {outcome}" for name, outcome in RESULTS))
sys.exit(1 if failed else 0)
