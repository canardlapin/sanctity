#!/usr/bin/env python3
"""Qualify a distribution using only its files, Java and disposable PostgreSQL."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import signal
import socket
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
import uuid
import zipfile

PG_IMAGE = "postgres@sha256:b0f9560a2de083e2cc7382e75f808c7381a32852a7ec49117deedb300e552b24"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifact", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--large-import", type=float, default=0.0, metavar="GIB",
                        help="Also add a staged study of this many GiB with the packaged command and record wall time and "
                             "peak memory, then interrupt a second import and resume it. Not run by default: it needs the disk space.")
    args = parser.parse_args()
    artifact = args.artifact.resolve()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    checks = []
    receipt = {"schemaVersion": 1, "artifact": artifact.name, "artifactSha256": sha(artifact.read_bytes()),
               "postgresImage": PG_IMAGE, "checks": checks, "status": "failed",
               "scope": "Synthetic single-host Java-only packaged runtime; not institutional qualification"}
    container = None
    server = None
    secret = None
    server_log = None
    password_canary = "ephemeral_test_only"
    runtime_password = "ephemeral_runtime_only"
    unsafe_canary = "DO_NOT_PRINT_configuration_9c271"
    log_clean = True

    def command(argv, **kwargs):
        return subprocess.run(argv, check=True, capture_output=True, text=True, timeout=120, **kwargs).stdout.strip()

    try:
        with tempfile.TemporaryDirectory(prefix="sanctity packaged runtime ") as directory:
            runtime = Path(directory).resolve()
            os.chmod(runtime, 0o700)
            with zipfile.ZipFile(artifact) as z:
                names = z.namelist()
                check(len(names) == len(set(names)), "duplicate archive entry")
                roots = {PurePosixPath(n).parts[0] for n in names}
                check(len(roots) == 1, "multiple distribution roots")
                prefix = next(iter(roots))
                check(prefix.startswith("sanctity-"), "invalid distribution root")
                manifest = json.loads(z.read(prefix + "/manifest.json"))
                check(set(names) == {prefix + "/" + p for p in manifest["files"]} | {prefix + "/manifest.json"},
                      "manifest does not describe exact archive contents")
                for name in names:
                    parts = PurePosixPath(name)
                    check(not parts.is_absolute() and ".." not in parts.parts and "\\" not in name,
                          "unsafe archive path")
                    check(z.getinfo(name).external_attr >> 16 & 0o170000 == 0o100000, "non-regular archive member")
                    data = z.read(name)
                    relative = name[len(prefix) + 1:]
                    if relative != "manifest.json":
                        expected = manifest["files"][relative]
                        check(sha(data) == expected["sha256"] and len(data) == expected["bytes"], "payload mismatch: " + relative)
                    destination = runtime / name
                    destination.parent.mkdir(parents=True, exist_ok=True)
                    destination.write_bytes(data)
                    os.chmod(destination, 0o755 if relative == "bin/sanctity" else 0o644)
                entries = set()
                for dependency in manifest["dependencies"]:
                    check(dependency["licenses"], "missing license inventory")
                    data = z.read(prefix + "/" + dependency["path"])
                    check(sha(data) == dependency["sha256"], "dependency digest mismatch")
                    with zipfile.ZipFile(io.BytesIO(data)) as jar:
                        entries.update(jar.namelist())
                for required in ("sanctity/app/ServiceMain.class", "sanctity/app/ApiServer.class",
                                 "sanctity/app/RepositoryCli.class", "sanctity/app/RecoveryCli.class",
                                 "sanctity/app/MigrationCli.class", "sanctity/service-build.properties"):
                    check(required in entries, "missing entry point/resource: " + required)
                check(any(p.endswith(".sql") for p in entries), "SQL migrations missing")
                check(any(p.endswith("index.html") for p in entries), "console missing")
                check("sanctity/processing/TemporalDerivativeInterpreter.class" in entries, "derivative reader missing")
                check(not any(p.startswith(("sanctity/processing/Local", "sanctity/processing/MriQcProducer",
                                            "sanctity/processing/TemporalProducer", "munit/")) or p == "sanctity/app/Demo.class"
                              or p.endswith(".py") for p in entries), "development/analysis payload in runtime")
                receipt["manifestSha256"] = sha(z.read(prefix + "/manifest.json"))
                receipt["sourceInventorySha256"] = manifest["sourceInventorySha256"]
                receipt["runtimeJarCount"] = len(manifest["dependencies"])
            checks.append("exact payload/dependency digests, runtime resources, licenses and module exclusion")
            binary = runtime / "runtime-bin"
            binary.mkdir()
            for name in ("java", "dirname"):
                resolved = shutil.which(name)
                check(resolved is not None, "missing prerequisite: " + name)
                (binary / name).symlink_to(Path(resolved).resolve())
            env = {"PATH": str(binary), "HOME": str(runtime), "TMPDIR": str(runtime), "LANG": "C.UTF-8"}
            launch = runtime / prefix / "bin/sanctity"

            def cli(*arguments):
                return command([str(launch), *arguments], cwd=runtime, env=env)

            receipt["versionOutput"] = cli("--version")
            check("serve" in cli("--help"), "help unavailable")
            bad = subprocess.run([str(launch), "demo"], cwd=runtime, env=env, capture_output=True, timeout=30)
            check(bad.returncode == 2, "unknown/demo dispatch must fail")
            checks.append("Java-only launcher with spaces, no source/build-tool PATH, version/help and invalid command")
            container = command(["docker", "run", "-d", "--label", "io.sanctity.purpose=package-smoke",
                                 "-e", "POSTGRES_USER=sanctity_test", "-e", "POSTGRES_PASSWORD=ephemeral_test_only",
                                 "-e", "POSTGRES_DB=sanctity_test", "-p", "127.0.0.1::5432", PG_IMAGE])
            deadline = time.monotonic() + 60
            while subprocess.run(["docker", "exec", container, "pg_isready", "-h", "127.0.0.1", "-U", "sanctity_test"],
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
                check(time.monotonic() < deadline, "PostgreSQL startup timeout")
                time.sleep(0.25)
            pg_port = command(["docker", "port", container, "5432/tcp"]).rsplit(":", 1)[1]
            storage = runtime / "managed blobs"
            storage.mkdir(mode=0o700)
            password_file = runtime / "database-password"
            password_file.write_text(password_canary + "\n")
            os.chmod(password_file, 0o600)
            env.update(SANCTITY_JDBC_URL="jdbc:postgresql://127.0.0.1:" + pg_port + "/sanctity_test",
                       SANCTITY_DB_USER="sanctity_test", SANCTITY_DB_PASSWORD_FILE=str(password_file),
                       SANCTITY_STORAGE=str(storage))
            runtime_file = runtime / "runtime-password"
            runtime_file.write_text(runtime_password + "\n")
            os.chmod(runtime_file, 0o600)
            command(["docker", "exec", container, "psql", "-U", "sanctity_test", "-d", "sanctity_test", "-v", "ON_ERROR_STOP=1", "-c",
                     "CREATE ROLE sanctity_runtime LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD 'ephemeral_runtime_only'; "
                     "CREATE ROLE sanctity_migrator LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD 'ephemeral_test_only'; "
                     "REVOKE CREATE,TEMPORARY ON DATABASE sanctity_test FROM PUBLIC; REVOKE CREATE ON SCHEMA public FROM PUBLIC; "
                     "GRANT CREATE ON DATABASE sanctity_test TO sanctity_migrator;"])
            env["SANCTITY_DB_USER"] = "sanctity_migrator"
            service_env = dict(env, SANCTITY_DB_USER="sanctity_runtime", SANCTITY_DB_PASSWORD_FILE=str(runtime_file))

            def rejected(overrides, unset=()):
                settings = dict(service_env)
                for key in unset:
                    settings.pop(key, None)
                settings.update(overrides)
                failed = subprocess.run([str(launch), "serve"], cwd=runtime, env=settings,
                                        capture_output=True, text=True, timeout=25)
                combined = failed.stdout + failed.stderr
                check(failed.returncode != 0, "invalid service settings were accepted")
                check(all(value not in combined for value in (password_canary, runtime_password, unsafe_canary, str(runtime))),
                      "configuration or exception diagnostics leaked protected values")
                check("Exception" not in combined and "at sanctity." not in combined, "raw startup exception escaped")

            rejected({}, ("SANCTITY_DB_PASSWORD_FILE",))
            rejected({"SANCTITY_DB_PASSWORD": password_canary})
            rejected({"SANCTITY_JDBC_URL": "jdbc:postgresql://127.0.0.1:" + pg_port + "/" + unsafe_canary})
            rejected({"SANCTITY_JDBC_URL": "jdbc:postgresql://127.0.0.1/test?password=" + unsafe_canary})
            rejected({"SANCTITY_HTTP_PORT": "65536"})
            rejected({"SANCTITY_PUBLIC_ORIGIN": "http://" + unsafe_canary + ".invalid"})
            rejected({"SANCTITY_STORAGE": str(runtime / unsafe_canary)})
            os.chmod(storage, 0o500)
            rejected({})
            os.chmod(storage, 0o700)
            os.chmod(runtime_file, 0o644)
            rejected({})
            os.chmod(runtime_file, 0o600)
            alias = runtime / "alias"
            alias.symlink_to(storage, target_is_directory=True)
            rejected({"SANCTITY_STORAGE": str(alias)})
            checks.append("invalid database/secret/origin/port/storage settings fail closed with canary-free diagnostics")
            cli("migrate", "--runtime-role", "sanctity_runtime")
            cli("migrate")
            checks.append("packaged SQL migrations applied and repeated successfully")
            rejected({"SANCTITY_DB_USER": "sanctity_migrator", "SANCTITY_DB_PASSWORD_FILE": str(password_file)})
            for arguments in (("migrate",), ("repository", "create", str(uuid.uuid4()), str(uuid.uuid4())),
                              ("repository", "issue-credential", str(uuid.uuid4()), "60", "forbidden", str(runtime / "forbidden-token")),
                              ("recovery", "capture-policy", str(runtime / "forbidden-policy")),
                              ("migrate", "--organization-preview", str(uuid.uuid4()), str(runtime / "forbidden-preview"))):
                attempt = subprocess.run([str(launch), *arguments], cwd=runtime, env=service_env,
                                         capture_output=True, text=True, timeout=25)
                check(attempt.returncode != 0, "runtime login reached a trusted operator command")
                check(all(s not in attempt.stdout + attempt.stderr for s in (password_canary, runtime_password, unsafe_canary)),
                      "privilege denial leaked configuration")
            check(not (runtime / "forbidden-token").exists() and not (runtime / "forbidden-policy").exists() and not (runtime / "forbidden-preview").exists(),
                  "privileged command left an unauthorized output")
            checks.append("runtime cannot migrate/bootstrap/issue credentials/capture policy; privileged login cannot serve")
            principal, custodian = str(uuid.uuid4()), str(uuid.uuid4())
            dataset = json.loads(cli("repository", "create", principal, custodian))["dataset"]
            credential_file = runtime / "credential.json"
            # The credential must outlive everything before the HTTP checks, which the large import lengthens.
            lifetime = "600" if args.large_import <= 0 else "7200"
            issuance = cli("repository", "issue-credential", principal, lifetime, "package-smoke", str(credential_file))
            credential = json.loads(credential_file.read_text())
            secret = credential["token"]
            check(secret not in issuance and credential_file.stat().st_mode & 0o777 == 0o600,
                  "credential privacy failure")
            source = runtime / "native source"
            source.mkdir()
            description = b'{"Name":"Package smoke fixture","BIDSVersion":"1.10.0","DatasetType":"raw"}\n'
            (source / "dataset_description.json").write_bytes(description)
            (source / "README").write_text("Synthetic packaging fixture; no human data.\n")
            imported = cli("repository", "import", principal, dataset, str(source), str(storage), "package-smoke-import")
            checks.append("trusted create, private credential issuance and native import from packaged resources")
            exported = runtime / "exported release"
            export = json.loads(cli("repository", "export", principal, dataset, json.loads(imported[imported.index("{"):])["release"],
                                    str(storage), str(exported)))
            listed = sorted(Path(export["checksums"]).read_text().splitlines())
            check(sorted(p.name for p in exported.iterdir()) == ["README", "dataset_description.json"] and
                  (exported / "dataset_description.json").read_bytes() == description and export["files"] == 2 and
                  listed == sorted(f"{hashlib.sha256((exported / name).read_bytes()).hexdigest()}  exported release/{name}"
                                   for name in ("README", "dataset_description.json")),
                  "operator export must reproduce the release and list its checksums")
            again = subprocess.run([str(launch), "repository", "export", principal, dataset, export["release"], str(storage), str(exported)],
                                   cwd=runtime, env=env, capture_output=True, timeout=120)
            check(again.returncode != 0, "export must refuse an existing destination")
            checks.append("operator export reproduces the release in a new directory and lists its checksums")
            rebuilt = json.loads(cli("repository", "rebuild-catalog", str(storage)))
            check(rebuilt == {"withoutRecord": 0, "stored": 0}, "an imported release must already have its catalog record")
            checks.append("operator import stores the release's catalog record; the backfill finds nothing to do")
            # IN4: a second folder is added to the current release and stops at a candidate. The packaged command says
            # why it will not run, in words, and accepts the candidate when repeated without --candidate.
            session = runtime / "second session"
            (session / "sourcedata" / "session-2").mkdir(parents=True)
            (session / "dataset_description.json").write_bytes(description)
            (session / "sourcedata" / "session-2" / "notes.txt").write_text("Synthetic second session.\n")
            first_release = json.loads(imported[imported.index("{"):])["release"]

            def refused(*arguments):
                attempt = subprocess.run([str(launch), "repository", "import", principal, dataset, *arguments],
                                         cwd=runtime, env=env, capture_output=True, text=True, timeout=120)
                check(attempt.returncode != 0, "the import should have been refused: " + " ".join(arguments[2:]))
                return attempt.stderr
            check("already has a release" in refused(str(session), str(storage), "package-smoke-plain"), "a plain import onto a release must say to use --add")
            check("--candidate" in refused(str(session), str(storage), "package-smoke-option", "--publish"), "an unknown import option must list the options")
            staged = cli("repository", "import", principal, dataset, str(session), str(storage), "package-smoke-add", "--add", "--candidate")
            staged = json.loads(staged[staged.index("{"):])
            check(staged["base"] == first_release and "release" not in staged and staged["read"] == "/v1/candidates/" + staged["candidate"],
                  "an addition stopped for review must name its candidate and base")
            waiting = refused(str(session), str(storage), "package-smoke-other", "--add", "--candidate")
            check(staged["candidate"] in waiting and "--despite-pending" in waiting, "a second import must name the candidate that is waiting")
            added = cli("repository", "import", principal, dataset, str(session), str(storage), "package-smoke-add", "--add")
            added = json.loads(added[added.index("{"):])
            check(added["operation"] == staged["operation"] and added["release"] != first_release, "repeating without --candidate must accept that candidate")
            repeated = cli("repository", "import", principal, dataset, str(session), str(storage), "package-smoke-add", "--add")
            check(json.loads(repeated[repeated.index("{"):]) == added, "repeating an accepted import must change nothing")
            checks.append("operator import adds a folder to the current release, stops at a candidate, explains refusals and accepts on repeat")
            if args.large_import > 0:
                # IN4: a study larger than a browser upload allows, timed, and an import killed part-way and resumed.
                def staged_study(name, mebibytes):
                    folder = runtime / name
                    (folder / "sourcedata" / name.replace(" ", "-")).mkdir(parents=True)
                    block, written, index = os.urandom(1024 * 1024), 0, 0
                    while written < mebibytes:
                        size = min(512, mebibytes - written)
                        with (folder / "sourcedata" / name.replace(" ", "-") / f"part-{index:03d}.bin").open("wb") as out:
                            out.write(f"{name} {index}".encode())      # no two files share their bytes
                            for _ in range(size):
                                out.write(block)
                        written, index = written + size, index + 1
                    return folder, index

                def tree_rss(root):
                    rows = [tuple(map(int, line.split())) for line in subprocess.run(["ps", "-axo", "pid=,ppid=,rss="], capture_output=True, text=True).stdout.splitlines()
                            if len(line.split()) == 3]
                    children, held = {}, {pid: rss for pid, _, rss in rows}
                    for pid, parent, _ in rows:
                        children.setdefault(parent, []).append(pid)
                    pending, total = [root], 0
                    while pending:
                        pid = pending.pop()
                        total += held.get(pid, 0)
                        pending += children.get(pid, [])
                    return total

                def blobs():
                    return sum(len(files) for _, _, files in os.walk(storage))

                def staged_import(folder, key, *options, kill_after_files=None):
                    began, before, peak = time.monotonic(), blobs(), 0
                    process = subprocess.Popen([str(launch), "repository", "import", principal, dataset, str(folder), str(storage), key, *options],
                                               cwd=runtime, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, start_new_session=True)
                    while process.poll() is None:
                        peak = max(peak, tree_rss(process.pid))
                        if kill_after_files is not None and blobs() >= before + kill_after_files:
                            os.killpg(process.pid, signal.SIGKILL)
                            process.wait()
                            return None, time.monotonic() - began, peak
                        time.sleep(0.2)
                    out, err = process.communicate()
                    check(process.returncode == 0, "the staged import failed: " + err[-300:])
                    return json.loads(out[out.index("{"):]), time.monotonic() - began, peak

                mebibytes = int(args.large_import * 1024)
                study, files = staged_study("large study", mebibytes)
                proposed, seconds, peak = staged_import(study, "package-large-add", "--add", "--candidate")
                check("candidate" in proposed and "release" not in proposed, "the large study must stop at a candidate")
                accepted, accept_seconds, _ = staged_import(study, "package-large-add", "--add")
                check(accepted["operation"] == proposed["operation"] and "release" in accepted, "the large study's candidate must be accepted on repeat")
                # A second study is killed after its second file is stored, then repeated with the same key.
                second, second_files = staged_study("interrupted study", 2048)
                killed, _, _ = staged_import(second, "package-interrupted-add", "--add", kill_after_files=2)
                check(killed is None, "the second import finished before it could be interrupted")
                resumed, resume_seconds, _ = staged_import(second, "package-interrupted-add", "--add")
                again, _, _ = staged_import(second, "package-interrupted-add", "--add")
                check(resumed == again and resumed["release"] != accepted["release"], "the resumed import must make exactly one release")
                receipt["largeImport"] = {"gibibytes": round(mebibytes / 1024, 2), "files": files, "toCandidateSeconds": round(seconds, 1),
                                          "acceptSeconds": round(accept_seconds, 1), "peakResidentMiB": round(peak / 1024, 1),
                                          "interrupted": {"gibibytes": 2.0, "files": second_files, "resumeSeconds": round(resume_seconds, 1)}}
                checks.append(f"a staged study of {mebibytes / 1024:.1f} GiB reaches a candidate in {seconds:.0f} s at a peak of {peak / 1024:.0f} MiB resident; "
                              f"an import killed part-way resumes with the same key and makes one release")
            with socket.socket() as port_socket:
                port_socket.bind(("127.0.0.1", 0))
                env["SANCTITY_HTTP_PORT"] = str(port_socket.getsockname()[1])
                service_env["SANCTITY_HTTP_PORT"] = env["SANCTITY_HTTP_PORT"]
            rejected({})  # Same free-port configuration serves only after bootstrap.
            legacy_policy = runtime / "legacy-policy.json"
            cli("recovery", "capture-policy", str(legacy_policy))
            operator = str(uuid.uuid4())
            preview_file = runtime / "organization-preview.json"
            preview_output = cli("migrate", "--organization-preview", operator, str(preview_file))
            preview_digest = preview_output.strip().split()[-1]
            check(len(preview_digest) == 64 and preview_file.stat().st_mode & 0o777 == 0o600,
                  "preview must have a digest and private permissions")
            cli("migrate", "--organization-bootstrap", operator, preview_digest)
            cli("migrate", "--organization-bootstrap", operator, preview_digest)
            checks.append("unbootstrapped startup denied; private reviewed organization preview and idempotent bootstrap")
            server_log = (output / "service.log").open("w")
            server = subprocess.Popen([str(launch), "serve"], cwd=runtime, env=service_env, stdout=server_log, stderr=subprocess.STDOUT)
            base = "http://127.0.0.1:" + env["SANCTITY_HTTP_PORT"]

            def request(path, token=None, extra_headers=None):
                headers = {"Authorization": "Bearer " + token} if token else {}
                headers.update(extra_headers or {})
                req = urllib.request.Request(base + path, headers=headers)
                try:
                    with urllib.request.urlopen(req, timeout=3) as response:
                        return response.status, response.read(), dict(response.headers)
                except urllib.error.HTTPError as error:
                    return error.code, error.read(), dict(error.headers)

            deadline = time.monotonic() + 30
            while True:
                check(server.poll() is None, "service exited before serving")
                try:
                    status, html, _ = request("/")
                    if status == 200:
                        break
                except urllib.error.URLError:
                    pass
                check(time.monotonic() < deadline, "API startup timeout")
                time.sleep(0.2)
            check(b"<html" in html.lower(), "console asset not served")
            rejected({})  # The bound port must fail, without echoing driver/configuration context.
            check(request("/", extra_headers={"Host": unsafe_canary + ".invalid", "X-Forwarded-Host": "127.0.0.1"})[0] == 400,
                  "host bypass via proxy headers")
            check(request("/", extra_headers={"Origin": "https://" + unsafe_canary + ".invalid"})[0] == 403,
                  "cross-origin request accepted")
            check(request("/", extra_headers={"Forwarded": unsafe_canary, "X-Real-IP": unsafe_canary})[0] == 200,
                  "untrusted forwarding metadata affected local request")
            checks.append("live port collision and Host/Origin checks resist forwarded-header substitution")
            check(request("/v1/me")[0] == 401, "anonymous API unexpectedly authorized")
            status, me, _ = request("/v1/me", secret)
            check(status == 200 and json.loads(me)["principal"] == principal, "credential authentication failed")
            status, state, _ = request("/v1/datasets/" + dataset, secret)
            check(status == 200 and json.loads(state)["head"], "import did not publish a release")
            release = json.loads(state)["head"]
            status, content, headers = request("/v1/datasets/" + dataset + "/releases/" + release + "/file?path=dataset_description.json", secret)
            check(status == 200 and content == description, "packaged byte retrieval differs from input")
            check(next(v for k, v in headers.items() if k.lower() == "x-sanctity-sha256") == sha(description), "delivery digest incorrect")
            checks.append("live console, anonymous denial, authenticated identity, accepted head and byte-exact HTTP delivery")
            # The serving login, not the operator, accepts a release. Every table that acceptance writes must be
            # granted to it by `migrate --runtime-role`; a table left out fails here, as release_catalog once did.
            def post(path, token, body=None, extra_headers=None):
                headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
                headers.update(extra_headers or {})
                req = urllib.request.Request(base + path, data=b"" if body is None else json.dumps(body).encode(), headers=headers, method="POST")
                try:
                    with urllib.request.urlopen(req, timeout=15) as response:
                        return response.status, response.read()
                except urllib.error.HTTPError as error:
                    return error.code, error.read()
            renamed = b'{"Name":"Package smoke fixture, renamed","BIDSVersion":"1.10.0","DatasetType":"raw"}\n'
            status, preview = post("/v1/datasets/" + dataset + "/releases/" + release + "/corrections", secret,
                                   {"path": "dataset_description.json", "text": renamed.decode(), "reason": "Renamed through the serving login"})
            check(status in (200, 201), "the serving login could not prepare a correction: " + preview.decode()[:200])
            status, accepted = post("/v1/candidates/" + json.loads(preview)["candidate"]["id"] + "/accept", secret,
                                    extra_headers={"Idempotency-Key": "package-smoke-accept"})
            check(status == 200, "the serving login could not accept a release: " + accepted.decode()[:200])
            release, description = json.loads(accepted)["ref"]["release"], renamed
            status, record, _ = request("/v1/datasets/" + dataset + "/releases/" + release + "/catalog", secret)
            check(status == 200 and json.loads(record)["title"] == "Package smoke fixture, renamed",
                  "a release accepted through the service must have its catalog record")
            checks.append("the serving login accepts a release over HTTP and its catalog record is stored")
            policy = runtime / "policy.json"
            attempt = subprocess.run([str(launch), "recovery", "capture-policy", str(policy)],
                                     cwd=runtime, env=env, capture_output=True, timeout=30)
            check(attempt.returncode != 0 and not policy.exists(), "legacy recovery accepted organization state")
            cli("repository", "revoke-credential", credential["credential"])
            check(request("/v1/me", secret)[0] == 401, "revoked credential remained usable")
            checks.append("legacy policy capture refused after organization bootstrap; live credential revocation")
            # A real TERM and KILL of the packaged process must preserve accepted state
            # and live revocation. Stream drain/timeout is separately exercised by service tests.
            for force in (False, True):
                started_stop = time.monotonic()
                server.kill() if force else server.terminate()
                server.wait(timeout=15)
                check(time.monotonic() - started_stop < 15, "service did not stop within configured bound")
                server = subprocess.Popen([str(launch), "serve"], cwd=runtime, env=service_env,
                                          stdout=server_log, stderr=subprocess.STDOUT)
                deadline = time.monotonic() + 30
                while True:
                    check(server.poll() is None, "service exited during restart")
                    try:
                        if request("/")[0] == 200:
                            break
                    except (urllib.error.URLError, ConnectionError):
                        pass
                    check(time.monotonic() < deadline, "restart timeout")
                    time.sleep(0.2)
                check(request("/v1/me", secret)[0] == 401, "restart restored revoked access")
                replacement_file = runtime / ("credential-restart-" + str(force) + ".json")
                cli("repository", "issue-credential", principal, "600", "restart", str(replacement_file))
                replacement = json.loads(replacement_file.read_text())["token"]
                status, restarted, _ = request("/v1/datasets/" + dataset, replacement)
                check(status == 200 and json.loads(restarted)["head"] == release, "accepted identity changed on restart")
                status, data, _ = request("/v1/datasets/" + dataset + "/releases/" + release + "/file?path=dataset_description.json", replacement)
                check(status == 200 and data == description, "accepted bytes changed on restart")
            checks.append("packaged SIGTERM/SIGKILL restart preserves exact accepted release/bytes and credential revocation")
            receipt["postgresVersion"] = command(["docker", "exec", container, "postgres", "--version"])
            receipt["status"] = "passed"
    finally:
        if server is not None:
            server.terminate()
            try:
                server.wait(timeout=10)
            except subprocess.TimeoutExpired:
                server.kill()
                server.wait(timeout=10)
        if server_log is not None:
            server_log.close()
            log = output / "service.log"
            # Assert against raw output. Redacting it here would hide a service defect.
            log_clean = all(value not in log.read_text() for value in (secret or unsafe_canary, password_canary, runtime_password, unsafe_canary))
            if not log_clean:
                receipt["status"] = "failed"
        if container:
            subprocess.run(["docker", "rm", "-fv", container], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=30)
        (output / "receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")
    check(log_clean, "raw service log contains a credential or proxy canary")
    print(json.dumps(receipt, indent=2))


if __name__ == "__main__":
    main()
