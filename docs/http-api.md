# Authenticated repository API

This slice makes the existing release and curation contracts available through an authenticated HTTP boundary. It includes a loopback http4s server, operator commands and an [OpenAPI 3.1 contract](http-api.openapi.json).

The server also serves the browser console at `/`. Sign in with a configured institution or an operator-issued
token; its release, correction, query and access screens use the
same authenticated `/v1` routes. `/?demo` uses synthetic browser fixtures. The
static shell/assets are public; repository data and mutations require the API's
current authority checks. See the [v4g baseline and adoption gates](implementation-plan.md#console-baseline-and-adoption)
for regression contracts, backend proof and remaining accessibility qualification.

## Console checks and VoiceOver exercise

Run `bash scripts/check-console.sh` for the recovered v4g browser gate and the
seven-failure replay against the retained v4f build. It installs locked test-only
dependencies, builds specimens from current UI sources and writes logs plus a
source-hashed receipt under `target/console-check.*/`. The original
[review evidence](evidence/console/recovery-manifest.json) remains unchanged.
These checks use synthetic fixtures; the PostgreSQL runner separately executes
ConsoleSuite against the real HTTP/backend contracts. Twenty-five later probes
cover event, behavioural and DWI gradient corrections (row-level preview, blocked
rows, tab entry, lost-update protection), unconfirmed `policy_pending` /
`policy_outcome_unknown` grant and revoke outcomes, fixing a finding from where it
is reported, grouped metadata changes, folded identifiers, a receipt that restates
the accepted change, release provenance (story, lineage reasons and an overview),
findings on tree folders, relationships grouped by subject, and layout fixes. The
v4f build predates these features, so the receipt records their v4f outcomes
without requiring them.

Run `bash scripts/check-console-backend.sh` for the complete browser-to-backend
rehearsal. It requires Docker, Node and the existing Java/sbt build prerequisites;
the script installs the locked browser dependencies and Chromium. It starts a
pinned disposable PostgreSQL container, imports invented BIDS data with real
NIfTI headers, and serves the normal console/API on an ephemeral loopback port.
Three isolated browser sessions use short-lived credentials passed to the
browser runner over stdin. The rehearsal uses normal API requests and production
CSP, with no demo transport or request interception.

The scenarios cover authentication errors, metadata/relationships, subject-level
sidecar acceptance (after checking that Fix on the real TR finding proposes the
run sidecar), a frozen age query, conflicting edits by two principals, an
events-table correction started from Fix on the real finding (blocked, then
accepted), fixed-release sharing and revocation. The browser also re-assesses a
release that was recorded under earlier rules, verifies the same manifest and
resumes the pending correction. After the browser and HTTP server close,
independent SQL checks verify the dataset head, five releases and acceptance
receipts, frozen selection and revoked grant. Screenshots, redacted logs, source
hashes and results go under `target/console-backend.*/`. The test schema, temporary
storage and container are removed when the run ends. CI runs this as the separate
`console-backend` job and retains failure artifacts. This evidence does not supply
a VoiceOver result or a representative-data qualification.

Run `bash scripts/check-demo-instance.sh` with the locked Playwright dependencies
and Chromium installed to exercise the packaged Stage 1 workflow. The rehearsal
signs in with the local Keycloak provider, creates three datasets, fixes an MRI
timing finding, accepts Matching Pennies EEG and archives a protocol collection.
It compares stored bytes with the fixtures and writes release references to
`target/demo-check.*/curation.json`.

For the real screen-reader gate, run `node tests/console/serve.js` and open
`http://127.0.0.1:8093/?demo` in Safari. It serves only synthetic demo assets on
loopback. Use Cmd-F5 to enable VoiceOver; VO means Ctrl-Option. VO-Right/Left reads
items, Tab moves among controls, VO-U opens the rotor, and VO-Space activates.
The [original script](evidence/console/original/voiceover-script.md) is retained;
the following tasks consolidate the reviewer's five workflows and add conflict
recovery and an events-table correction. Record both desktop (1440×900) and narrow
(390×844, where supported) results. A resized desktop browser is not an iOS
VoiceOver qualification.

1. **Inspect admission and metadata.** Submit an empty token and confirm the error
   is announced; then use any demo token and the prefilled dataset. Read the
   Admitted status, admission policy and Assessment findings. Open the file tree
   to `sub-04/func/sub-04_task-rest_bold.nii.gz`: effective TR is 1.5 s and header
   spacing is 2 s. Check folder expanded/collapsed state, labels/units, inspector
   navigation, and filter focus/text while resizing.
2. **Correct the mismatch.** Choose Add sidecar and change the path to
   `sub-04/sub-04_task-rest_bold.json`. Set `{"RepetitionTime":2.0}`. Submit once
   without a reason to check error announcement/focus, then give a reason.
   Review the one affected file, the resolved mismatch, diff and content table;
   accept, open the new release and verify TR 2 s with the subject-level origin.
   Cell labels should not be spoken twice. In a fresh demo, try a negative TR
   and confirm blocking findings are encountered first and acceptance is disabled.
3. **Inspect fieldmaps.** Use Relationships to identify the AP fieldmap correcting
   a run; inspect the PA fieldmap and its unused status. Confirm link direction,
   endpoint names and disclosures can be understood without sight.
4. **Freeze a query.** In Query, set participant age at least `30`, freeze the
   selection, read its fixed release and result paths. Check numeric input labels,
   readable result tables and focus after navigation.
5. **Grant and revoke.** In Access, use synthetic recipient
   `6c1d8e2a-4b7f-4a90-b3e5-1f2d7c9a0e64`, fixed-release scope and both read actions.
   Create a grant; confirm announcement and focus on its Revoke control. Start
   revoking, cancel with Escape, then confirm a second attempt. Confirm the result
   is announced and actions are read in form order.
6. **Recover a concurrent correction.** Open
   `http://127.0.0.1:8093/conflict.html`. This test-only fixture prepares an EchoTime
   0.031 draft after a synthetic colleague accepts FlipAngle 60. Follow Correct
   the current head using VoiceOver. Read the changed-file warning and Your
   earlier edit disclosure. Current content must retain FlipAngle 60 and EchoTime
   0.03. Reapply EchoTime 0.031, preview and accept; check both values survive.
7. **Correct an events table.** Back in the demo, open
   `sub-03/func/sub-03_task-nback_run-1_events.tsv`. Its Assessment reports
   EventsOutsideWindow for rows 50 and 51 (window ends at 405 s). Choose Correct.
   The editor's hint should be read with it: Tab inserts a column separator, and
   Escape then Tab leaves the editor. Confirm both work and that leaving is
   discoverable from what is spoken. First change the onset in row 2 to `abc` and
   prepare the preview. Confirm that the blocking EventsNumber finding is read
   before others, that row 2 is announced as blocked by a finding, and that
   acceptance is disabled. Go back to edit. Restore row 2, set onsets 405.75 →
   399.0 and 406.5 → 400.0, then prepare again. Focus should land on "Table
   change". Each changed row should be read as "Was", then "Changed to", with each
   changed cell followed by "changed". At the narrow layout the change is read
   before the Candidate panel. Confirm EventsOutsideWindow is reported resolved,
   accept, and read the new release.

Report tester, date, OS/Safari/VoiceOver versions, viewport method and dimensions,
the source hashes printed by the fixture server, and pass/fail/not-run for each
task at each layout. Include exact spoken wording for missing/duplicated labels,
focus loss, unannounced errors or confusing outcomes. Any unsupported narrow
layout remains not run. Record the outcome in the console adoption receipt;
automated axe/keyboard results do not supply this human result.

## Credential and authority contract

An operator issues a random 256-bit opaque credential for an existing principal, with a label and a lifetime from one second to 30 days. PostgreSQL retains only its SHA-256 digest, principal, expiry, revocation state and audit events. SHA-256 is suitable here because the input is a generated high-entropy secret, not a human password. Several credentials can authenticate the same stable principal; rotating them changes neither attribution nor custody.

API clients send one `Authorization: Bearer <token>` header. When institutional sign-in is configured, the browser can start at `GET /auth/login`. The callback sets an eight-hour, host-only, Secure, HttpOnly, SameSite=Lax session cookie. Cookie-authenticated writes and `POST /auth/logout` require the configured Origin and `X-Sanctity-CSRF: 1`. Explicit bearer authentication takes precedence. Both methods use the principal's current catalog authority. `GET /auth/config` reports whether institutional sign-in is enabled.

The server redeems the code with PKCE S256 and checks the signed ID token against the configured issuer, its published keys, the registered client and the one-use login nonce. The callback URL is built from the configured public origin. Pending logins are browser-bound and expire after five minutes. Restarting a service cancels its pending logins. Completed sessions live in the catalog. [OpenID Connect Core](https://openid.net/specs/openid-connect-core-1_0.html) · [Nimbus ID-token validation](https://connect2id.com/products/nimbus-oauth-openid-connect-sdk/examples/validating-id-tokens)

A steward can call `GET /v1/datasets/{dataset}/recipients?q={name}` to find up to 20 active bound principals by a case-insensitive display-name substring. Each result supplies a name and stable principal ID for the existing grant endpoint. The directory uses the same access check as inspecting grants.

The PostgreSQL adapter rechecks credential liveness inside each authorized transaction and locks the credential against concurrent revocation. A request that authenticated before revocation cannot later publish with that stale context. Revocation and an already running catalog transaction serialize at that lock. Expiry is checked at authorization boundaries, rather than retroactively cancelling a transaction.

File delivery checks current grants and credential state before every 64 KiB chunk. Revocation stops subsequent application chunks; bytes already delivered or buffered in the transport cannot be recalled. Late revocation or integrity failure aborts a download, so clients must require successful transport completion and verify the returned SHA-256 and size. Downloads do not use conditional cache responses.

### The access matrix

What each kind of caller can see through every route that returns data is written down
as one table, by hand, from the policy: `modules/app/src/test/scala/sanctity/app/AccessMatrix.scala`.
Its columns are ten standings: no access, may discover, reads metadata, reads content,
holds one fixed release, project member, steward, expired grant, revoked grant and
disabled account. Each cell states the outcome and the fields that standing may see.
Canary words and identifiers sit in what each standing must not learn, and no answer may
contain one.

The table runs through HTTP against PostgreSQL with an organization
(`AccessMatrixSuite` in the integration tests) and against the reference catalog for
the standings and routes it has. A route that returns data and has no row fails the
build, and so does a new route that is neither in the table nor recorded as a change.
To add a read route, add its row first.

### What a release says about itself

`GET /v1/datasets/{dataset}/releases/{release}/catalog` returns the release's descriptive record:

```json
{
  "kind": "bids",
  "title": "Resting-state pilot",
  "description": "A synthetic pilot study of resting-state recordings.",
  "descriptionFrom": "README",
  "creators": ["A. Researcher"],
  "keywords": [],
  "dataTypes": ["eeg", "func"],
  "license": "CC0",
  "identifiers": ["doi:10.0000/pilot"]
}
```

The record is taken from the release's own descriptor and nothing is inferred. For a BIDS dataset, `title`, `creators`, `keywords`, `license` and `identifiers` come from `Name`, `Authors`, `Keywords`, `License` and `DatasetDOI` in `dataset_description.json`; `description` is the beginning of the root README (at most 16,384 characters, with `descriptionFrom` naming the file); and `dataTypes` are the data types found in the release. For an archive, the same fields come from `archive_description.json`. A field the descriptor does not give is `null` or empty.

Each accepted release has its own record, stored in the transaction that accepts it. A later release never changes an earlier record. The record is a projection of the release and does not affect its identity. A release accepted before records were kept has none stored: a read then derives it from the retained descriptor by the same rules, and an operator can store such records with `repository rebuild-catalog` (see the service distribution guide), which never replaces an existing one.

The record can be read by anyone who may read that exact release's metadata, and by anyone who may discover that exact release ([ADR 005](decisions/005-discovery-shows-the-catalog-record.md)). Discovery shows the record and nothing else about the release: no file names, participants, per-file metadata, findings or history, and nothing about any other release. A private bundle is the exception: its record is read only by the person who made it. A steward who makes a release discoverable therefore shows its description, including the beginning of its README, to the recipient.

### Downloading a whole release

`GET /v1/datasets/{dataset}/releases/{release}/archive` streams one accepted release, or a subset that was accepted as its own release, as a zip. The archive holds one folder, `sanctity-DATASET-RELEASE` (the first eight characters of each identifier), with the files and directories exactly as released, including empty directories. Beside the folder is `SHA256SUMS.txt`, one line per file. After unpacking, verify the copy with:

```sh
shasum -a 256 -c SHA256SUMS.txt     # macOS
sha256sum -c SHA256SUMS.txt         # Linux
```

Entries are stored without compression and nothing is buffered on the server. The same release always yields the same bytes. `X-Sanctity-Manifest`, `X-Sanctity-Files` and `X-Sanctity-Bytes` state what the archive will contain. Access is checked as for a single file, before the first byte and on every 64 KiB read. If access ends during a download the transfer is aborted, and what arrived is not a valid archive: the zip's index is written only after every file was read in full. Treat a download as complete only when the transfer ended normally and the checksums verify.

An operator can export the same release to a new directory with `repository export` (see the service distribution guide). It writes the same checksum list beside the directory, as `NEW_DIRECTORY.sha256`.

The supported recovery flow invalidates **all restored API credentials** before opening the recovery gate. Operators issue fresh credentials after reconciling current authority. This deliberately avoids resurrecting a token whose revocation happened after the backup.

## Start and provision

Set the PostgreSQL variables documented in the [README](../README.md#run-the-postgresql-slice), plus:

```sh
export SANCTITY_STORAGE=/absolute/path/managed-storage
export SANCTITY_HTTP_PORT=8080
```

Choose stable UUIDs for the curator principal and institutional custodian. With local operator database access:

```sh
sbt 'app/runMain sanctity.app.RepositoryCli create PRINCIPAL_UUID CUSTODIAN_UUID'
sbt 'app/runMain sanctity.app.RepositoryCli import PRINCIPAL_UUID DATASET_UUID /absolute/path/bids /absolute/path/managed-storage import-001'
sbt 'app/runMain sanctity.app.RepositoryCli issue-credential PRINCIPAL_UUID 3600 curator-client /absolute/path/new-credential.json'
sbt 'app/runMain sanctity.app.ApiServer'
```

Replace the uppercase identifiers with the chosen UUIDs and the dataset ID printed by `create`. Import uses the durable inventory/checkpoint/lease workflow. Retry with the same source, dataset, principal and key to resume or retrieve its accepted receipt. The declared source inventory must remain available to this CLI's `begin` step, even though the underlying journal can reconcile an already accepted candidate without rereading source bytes.

Credential issuance creates a new file with POSIX mode `0600`; existing files are never overwritten. The file contains `credential`, `principal`, `expiresAt` and `token`. The token is never printed. Issuance fails for an unknown principal and confers no grants. A failed credential-file write revokes that newly issued credential.

The server binds only `127.0.0.1`. External deployment requires a TLS reverse proxy and an appropriately protected origin host. It does not interpret forwarded identities or implement OAuth/OIDC browser login. There are at most 64 connections and eight concurrent request-preparation operations; these are bounded starting settings, not measured production capacity.

To revoke a credential:

```sh
sbt 'app/runMain sanctity.app.RepositoryCli revoke-credential CREDENTIAL_UUID'
```

Dataset creation, local import, credential administration and recovery are trusted operator commands. They are not HTTP routes. Operators already hold database access; this CLI is not an additional authorization perimeter.

## HTTP workflows

Every `/v1` route requires authentication. There are no raw blob-digest, local-filesystem, arbitrary-manifest, arbitrary-activity or arbitrary-interpretation endpoints.

| Method and path | Result |
| --- | --- |
| `GET /v1/me` | Authenticated stable principal |
| `GET /v1/datasets/{dataset}` | Current head; requires dataset-wide metadata authority |
| `GET /v1/datasets/{dataset}/releases/{release}` | Pinned public inventory, interpretation identity and assessment; `provenance` with dataset-wide metadata authority |
| `GET /v1/datasets/{dataset}/releases/{release}/metadata?path=...` | Effective values, origins and override history |
| `GET /v1/datasets/{dataset}/releases/{release}/file?path=...` | Authorized chunked bytes, `X-Sanctity-SHA256` and `X-Sanctity-Size` |
| `GET /v1/datasets/{dataset}/releases/{release}/catalog` | What the release says about itself: title, description, creators, keywords, data types, licence and identifiers; requires `ReadMetadata` or `Discover` on that release |
| `GET /v1/datasets/{dataset}/releases/{release}/archive` | The whole release as one zip with a checksum list; requires `ReadContent` on that release |
| `POST /v1/datasets/{dataset}/releases/{release}/corrections` | A prepared candidate plus content and metadata impact |
| `POST /v1/datasets/{dataset}/releases/{release}/reassessments` | The same content read under the current rules, as a candidate with its impact; body `{"reason": "..."}` |
| `GET /v1/candidates/{candidate}` | Preparation identity and assessment |
| `POST /v1/candidates/{candidate}/accept` | Durable acceptance receipt; requires `Idempotency-Key` |
| `POST /v1/datasets/{dataset}/grants` | Curator-controlled grant to a principal |
| `DELETE /v1/datasets/{dataset}/grants/{grant}` | Revoke a grant |
| `GET /v1/datasets/{dataset}/grants` | The dataset's grants with state and effective expiry; requires current `ManageAccess` |
| `GET /v1/datasets/{dataset}/access?principal=...&permission=...[&release=...]` | Why a principal holds or lacks a permission: each basis with its expiry |
| `POST /v1/selections` | Persist a correlated query over pinned releases |
| `GET /v1/selections/{selection}?offset=0&limit=100` | Reauthorized, stable membership page |

Metadata inspection requires `ReadMetadata`; file delivery requires both `ReadMetadata` and `ReadContent` in this profile. Reading a candidate requires current `Propose` and dataset `ReadMetadata`; `Accept` alone does not disclose candidates. Replaying an acceptance receipt requires metadata access to its exact release today, not `Accept`, and keeps private-source and processing-input restrictions.

Grant inspection lists, for each grant: recipient, exact release (or `null` for
future releases), actions, creation and own expiry, the effective expiry (the
earliest of its own, a guest sponsorship's and any required appointment's), its
basis (`independent` or `derived`) and its state (`active`, `expired`, `revoked`
or `inactive`). It never names the issuer. An access explanation is available to
the principal themself, or to a current access manager for a principal already known
on that dataset. Its bases are `dataset-stewardship`, `project-role` (with role) and
`grant` (with release and whether it is derived), each with its expiry; project
names and issuers are omitted. Both reads need an initialized organization and
answer every denial, unknown dataset or unknown principal with the same 404. Fixed-release recipients can inspect their authorized release without learning or accessing the current dataset head. The public release representation omits source labels, private evidence references, retained converter files/logs and internal activity records. Curated BIDS paths and effective metadata are still part of the recipient's approved data.

A release's `provenance` records its curation history for callers with
dataset-wide `ReadMetadata`; for a fixed-release recipient it is `null`.
`proposedBy` and `acceptedBy` are `null` unless the caller can also propose or
manage access on the dataset. A release's `parent` is likewise `null` unless the
caller can read that parent release, so a fixed-release share never names another
release:

```json
{
  "kind": "metadata-correction",
  "reason": "Correct the acquisition timing",
  "proposedBy": "PRINCIPAL_UUID",
  "proposedAt": "2026-10-15T19:58:00Z",
  "acceptedBy": "PRINCIPAL_UUID",
  "changesFromParent": {
    "added": {"count": 1, "paths": ["sub-02/func/sub-02_task-nback_run-1_bold.json"]},
    "changed": {"count": 0, "paths": []},
    "removed": {"count": 0, "paths": []}
  }
}
```

`kind` is the activity that produced the release (`native-import`,
`metadata-correction`, `reinterpretation` and so on). `changesFromParent` is `null`
for a release without a parent; otherwise it compares files with the parent
release, with exact counts and at most 200 paths per group. It lists paths only,
never digests or source labels.

### Browser uploads and dataset growth

In the console, open a project, choose **New dataset**, and enter a name and a custodian ID recognized by the installation. Open **Upload a dataset** and select the dataset folder. To add a session later, open **Add files** on the current release, select the session folder, and set its destination, for example `sub-01/ses-02`. Review any listed replacements, upload the files, inspect the proposed changes and findings, then accept. A reload after the last file reopens the preview. For a partial transfer, reselect the same folder and destination to resume at the next missing file.

| Request | Result |
| --- | --- |
| `POST /v1/datasets/{dataset}/uploads` with `Idempotency-Key` | Opens or resumes an operation for the caller, dataset and exact inventory. The JSON body requires `base` (null for the first release), `replace` (the exact paths to overwrite) and `files` (path, byte size and lowercase SHA-256 for each file). |
| `PUT /v1/uploads/{operation}/file?path=…` | Receives raw `application/octet-stream` bytes and checkpoints the file after size and digest verification. |
| `GET /v1/uploads/{operation}` | Returns the verified paths, completion status and any candidate or acceptance receipt. |
| `POST /v1/uploads/{operation}/preview` | Assesses the complete proposed release and shows the differences from its base. Repeating the request reopens the same candidate. |
| `POST /v1/uploads/{operation}/accept` | Publishes an admissible candidate if its base is still the head. Retries return the original receipt. A competing acceptance returns HTTP 409. |

Raw BIDS, declared header QC derivatives and archival collections use these same requests. Imported QC carries a finding identifying its provenance as externally declared. Archive payloads retain their original paths and bytes. Uploads allow up to 2 GiB per file, 8 GiB per operation and 10,000 entries including directories in the combined inventory. The general HTTP JSON document limits also apply. The folder picker uploads files and their parent directories. Empty directories can be preserved through the native directory importer.

For a disclosed subset, send `POST /v1/datasets/{destination}/views` with a pinned `source` release reference, a frozen `selection` ID, `modality` (`mri` or `beh`), and a `disclosure` object listing permitted field names. The response is a preview. Use the candidate acceptance endpoint to publish it.

## Upgrades and re-assessment

Each release records the build of the rules that read it. After the service is
upgraded, that build differs for every existing release. This does not block work:

- When a correction is prepared against a release from an earlier build, the
  service reads that release again. If the result matches the record in
  everything except the build fingerprints, the correction proceeds.
- If the current rules read the release differently, or reach a different
  verdict, the correction is refused with 409 `reassessment_required`. Post to
  `.../reassessments` with a reason. The response is an ordinary candidate whose
  content is unchanged and whose preview shows what the rules now read
  differently. Accepting it makes that reading the head; the earlier release
  stays readable exactly as it was.

This keeps the effect of new rules separate from the effect of an edit. The
console offers a re-assessment preview after the refusal. Enter a separate
reason, review the current reading, and accept it to continue the original
correction against the new head. The console restores the pending edit when
the file's bytes still match the version it was written against.

### Data types and coverage levels

A dataset declares its kind in its own content. A root `dataset_description.json`
makes it a BIDS dataset; a root `archive_description.json` makes it an archive.
Exactly one of the two is required. A dataset keeps the kind its first release was
accepted with. A later release of the other kind is refused, and re-assessment does
not change that: deposit an archive that has been curated into BIDS as its own
dataset.

A release and a candidate report `levels`: what the repository did with each group
of files. Each file entry also carries its `group` and `level`. The file inspector shows
that level, and the upload preview shows coverage by data type.

| Level | What the repository did | What it claims |
| --- | --- | --- |
| `assessed` | Ran the content checks listed in the assessment | The stated checks passed or produced the listed findings |
| `described` | Read the BIDS name and sidecar metadata and indexed them for queries | The description is consistent; the recording was not opened |
| `preserved` | Stored the bytes, digest and path | Nothing about meaning |

```json
{
  "version": "sanctity-coverage-levels-v1",
  "summary": [
    { "group": "eeg", "level": "described", "files": 6 },
    { "group": "func", "level": "assessed", "files": 3 },
    { "group": "sourcedata", "level": "preserved", "files": 1 }
  ]
}
```

- **Assessed:** MRI (`anat`, `func`, `dwi`, `fmap`) and behavioural tables (`beh`).
- **Described:** `eeg`, `ieeg`, `meg`, `nirs`, `pet`, `perf` and `motion`.
- **Preserved:** `sourcedata/`, `code/`, `derivatives/` and `phenotype/`; any other
  top-level directory; data types without an installed profile; files inside a
  recording stored as a directory; and every file of an archive except its
  description. Each of the last four produces one warning per directory or data
  type, never one per file.

`levels` is `null` for a release interpreted before levels were recorded. An
archive has no scientific query index, so `POST /v1/selections` refuses it.

The described data types follow the file rules of the BIDS schema and are tested
against the names in the public BIDS example datasets. Metadata numbers are
reported with every digit the sidecar wrote. Files under `stimuli/` may have any
name. A `participants.tsv` that cannot be read produces a `ParticipantTable`
finding naming the row or column at fault.

`archive_description.json` requires a `Name`. `Description`, `License` and
`DatasetDOI` are text. `Authors`, `Keywords`, `DataTypes`, `Funding` and
`ReferencesAndLinks` are lists of text.

## Organization administration

Governed organization commands (F02.3) run as the authenticated principal. Each is
authorized by the shared decision function in the same transaction as its record
changes, its policy event and its retry receipt.

| Method and path | Who | Result |
| --- | --- | --- |
| `GET /v1/labs/{lab}` | Lab member | Lab record and generation; `roster` (memberships) for lab administrators only |
| `GET /v1/projects/{project}` | Project participant or owning-lab administrator | Project record and generation; `roster` (participations) for project stewards only |
| `GET /v1/datasets/{dataset}/placement` | Explicit dataset steward | Primary project, access policy, generation and stewardship appointments |
| `GET /v1/datasets/{dataset}/inheritance` | Explicit dataset steward | Recipients whose project roles would apply under `ProjectMembers`, with a `digest` |
| `POST /v1/labs/{lab}/rename`, `.../archive` | Lab administrator | Rename (`name`, `description`) or archive/unarchive (`archived`) |
| `POST /v1/labs/{lab}/projects` | Lab administrator | New project with an initial steward (`steward`, default the caller); 201 with `created.project` |
| `POST /v1/labs/{lab}/members`, `/v1/memberships/{id}/end` | Lab administrator | Appoint (`principal`, `role` member/admin, optional `expiresAt`) or end a membership |
| `POST /v1/projects/{project}/rename`, `.../archive` | Project steward | Rename or archive/unarchive |
| `POST /v1/projects/{project}/datasets` | Project contributor or steward | Empty dataset for a `custodian` already recorded by this installation, with optional `label`, `ExplicitOnly` placement and the caller as explicit steward; 201 with `created.dataset` |
| `POST /v1/datasets/{dataset}/rename` | Explicit dataset steward | Set the dataset's discovery `label` |
| `POST /v1/projects/{project}/participants`, `/v1/participations/{id}/end` | Project steward | Appoint (`principal`, `role` reader/contributor/steward, optional `membership` basis and `expiresAt`) or end a role |
| `POST /v1/datasets/{dataset}/stewards`, `/v1/stewardships/{id}/end` | Explicit dataset steward | Appoint or end explicit stewardship; the last eligible steward cannot be removed |
| `POST /v1/datasets/{dataset}/inheritance` | Explicit dataset steward | Set `policy`, confirming `previewDigest` from the preview just reviewed |
| `POST /v1/stewardships/{id}/transfer` | Explicit dataset steward | End this stewardship and appoint `principal` in one transition; 201 with `created.stewardship` |
| `POST /v1/datasets/{dataset}/moves` | Dataset, source-project or destination-project steward | Request a move to `destination` with `policy` (default `ExplicitOnly`) and optional `keepLink`; freezes the placement and both project generations; the requester's roles approve at once |
| `GET /v1/moves/{id}` | Requester or a holder of a required role | Request, approvals, the caller's roles and the preview: inheritance `lost` and `gained`, surviving stewards and the number of surviving grants |
| `POST /v1/moves/{id}/approve`, `.../commit`, `.../withdraw` | Holder of a required role (withdraw: also the requester) | Approve with every role the caller holds; commit once the dataset, source and destination stewards all currently approve; or withdraw |

### Directories

| Method and path | Result |
| --- | --- |
| `GET /v1/labs` | Labs the caller belongs to |
| `GET /v1/projects[?lab=...]` | Projects the caller participates in or administers through the owning lab |
| `GET /v1/projects/{project}/datasets` | Datasets placed in that project the caller may discover, plus discoverable linked datasets (`linked: true`); 404 if the project itself is not visible |
| `GET /v1/me/shares` | The caller's shares that include `Discover`: dataset, exact release (`null` for future releases) and the dataset label |

Each accepts `q` (case-insensitive search over the visible name or label, at most 200
characters), `limit` (1–100, default 25) and `cursor`. A page is
`{"items": [...], "total": N, "next": CURSOR|null}`; `total` counts only rows the caller
may see. Datasets show the steward-curated `label` (or `null`), never scientific
metadata, byte counts or a head. Stewards set the label at creation (`label`) or with
`POST /v1/datasets/{dataset}/rename`. A cursor belongs to its caller, directory and
query (another use is 400). Each later page re-evaluates current policy: if an entry the
caller can see in that directory appeared, disappeared or was renamed, the page is
answered with 409 and the caller restarts from the first page. Search and order ignore
letter case and do not depend on the server's locale or on how a name was composed.
Changes the caller cannot see never invalidate a cursor or alter a page.

### Finding a study

`GET /v1/search?q=WORDS` finds studies by what they say about themselves. It accepts the
same `limit` and `cursor` as the directories and returns the same page shape.

Each study the caller may discover is one entry:

- A caller who may discover a whole dataset gets one entry for it, described by the
  catalog record of its current release. The entry does not name that release.
- A caller who holds only a share fixed to one release gets that release, described by
  its own record. Words that occur only in another release find nothing.

Every word of `q` must occur in the steward's label or in the record: title, description,
creators, keywords, data types, licence or identifiers. Entries whose title holds every
word come first, then by title and identifier. Without `q`, every discoverable study is
listed by title.

| Field | Meaning |
| --- | --- |
| `dataset`, `release` | The study. `release` is set only for a share fixed to it |
| `label`, `title`, `kind`, `dataTypes` | The steward's label and the record's title, kind and data types |
| `excerpt` | A short passage of the description around the first word found |
| `access` | `listed` (the caller may only discover it), `metadata` or `content` |
| `project`, `lab` | Shown to a caller who may see them and may discover the whole dataset; a fixed share never names a project |

Matching, `total` and the pages are computed only from entries the caller may discover.
Text in a hidden dataset, a hidden project or another release never changes a result, a
count or a page boundary. A private bundle's record is never searched or shown. A release
accepted before records were kept is found by its label until
`repository rebuild-catalog` has stored its record. If the caller's own listing changes
between pages, the next page is answered with 409 and the search restarts.

A grant request may also name `Discover` and `ReadEvidence` and carry `expiresAt`
(RFC 3339, stored at microsecond precision); such shares need an initialized
organization. Discover is what makes a share appear in `/v1/me/shares`.

Every mutation needs an `Idempotency-Key` header and an `expected` object naming the
current generation of every record the command depends on, keyed `kind:id`
(`lab`, `project`, `membership`, `participation`, `placement`, `stewardship`):

```json
{"name": "Imaging methods", "expected": {"lab:LAB_UUID": 3}}
```

A missing key or `expected` object is answered with 428 `precondition_required`.
Stale or missing generations, a reused key with a different request, an
access-impact preview that no longer matches, and last-steward or archive refusals
are 409. Unknown records and principals without authority receive the same 404.
Server-minted identifiers derive from the caller, the parent record and the key, so
retrying after a lost response returns the original receipt and identifiers. A
retry is reauthorized first: after transferring away a stewardship, the former
steward's retry is denied, and the transfer still happened exactly once. A move
whose frozen placement or project generations changed must be requested again;
committing moves the placement only, keeping releases, bytes, receipts, custody,
explicit stewards and grants, and ending inheritance from the source project.
Stewardship recovery for a dataset with no eligible steward is an operator command. A
receipt states its durability as recorded: `LocalOnly`, `Pending` or `Durable`.
Lab creation, principal disablement and new custodians remain operator decisions.

A correction request has exactly these fields:

```json
{
  "path": "task-rest_bold.json",
  "text": "{\"TaskName\":\"rest\",\"RepetitionTime\":1.8}",
  "reason": "Correct the acquisition timing"
}
```

It produces a durable draft and candidate. Inspect `candidate.assessment`, `metadataChanges` and `relationshipChanges` (including changed direct dependency paths), then accept using the candidate ID and a stable idempotency key. Retrying acceptance returns the same receipt. Retrying correction preparation creates another draft; preparation is not claimed to be idempotent.

The same endpoint also accepts complete replacements of supported `_beh.tsv`,
`_events.tsv`, DWI `.bval` and `.bvec` documents. The outer request remains JSON;
`text` contains the TSV or gradient text. The repository re-assesses the supported
document and its dependants before acceptance. Behavioural study coverage and
limits are defined by the [behavioural profile](behavioural-profile.md).

A fixed-release read grant:

```json
{
  "recipient": "RECIPIENT_UUID",
  "release": "RELEASE_UUID",
  "actions": ["ReadMetadata", "ReadContent"]
}
```

A null or omitted `release` explicitly covers the dataset's future releases. Fixed-release grants permit reading only. Delegation and `ManageAccess` grants are unsupported.

Send an `Idempotency-Key` header to make the request safe to retry. The key names the grant for its caller and dataset. Repeating the same recipient, release, action set and expiry with that key returns the same grant and issues nothing new, so a request whose response was lost can be sent again. Using the key for any other grant is `409`, and so is repeating it after the grant was revoked: a retry never renews access. Current authority is checked first, so a caller who can no longer manage access gets the usual `404`. Without the header every request issues a new grant. The console sends one key per submission.

A query preserving same-session correlation:

```json
{
  "releases": [{"dataset": "DATASET_UUID", "release": "RELEASE_UUID"}],
  "participants": {
    "op": "hasSession",
    "conditions": [
      {"op": "suffix", "value": "T1w"},
      {"op": "all", "conditions": [
        {"op": "suffix", "value": "bold"},
        {"op": "entity", "name": "task", "value": "rest"}
      ]}
    ]
  },
  "artifacts": {"op": "suffix", "value": "bold"}
}
```

Save the selection ID to page the resolved membership. Every retrieval checks all contributing release grants again. Subsequent releases do not change its membership; revocation denies retrieval rather than silently shrinking the result.

## Limits and failures

JSON requests must use uncompressed `application/json`, valid UTF-8, unique keys and recognized fields. Limits are 4 MiB, nesting depth 32, 20,000 JSON nodes and 15 seconds to receive the body. Query limits remain 256 nodes, depth 16, 1–100 pinned releases and pages of 1–1,000 rows. Numeric query values use bounded plain decimal notation; exponent notation is rejected by this profile.

Responses use `Cache-Control: no-store` and `X-Content-Type-Options: nosniff`. Errors have a stable `{"error":"code"}` envelope; operational exception messages, paths and credentials are not reflected.

| Status | Meaning |
| --- | --- |
| 400 | Invalid or unsupported request |
| 401 | Missing, invalid, expired or revoked credential; Bearer challenge included |
| 404 | Absent or unauthorized resource |
| 408 | Body reception timeout |
| 409 | Concurrent-state or idempotency conflict (`conflict`), or the release must be re-assessed first (`reassessment_required`) |
| 413 | Request or query limit exceeded |
| 422 | Candidate assessment prevents acceptance |
| 500 | Repository operation or integrity failure |
| 503 | Authentication unavailable or recovery gate closed |

An authenticated mutation may return 404 if its credential is revoked between authentication and the transaction. A stream failure occurs after headers have been sent and cannot become a JSON error response.

## Verification and remaining work

`scripts/check-journeys.sh` runs the journey scripts (`scripts/journeys.py`): each journey from the
[plan](plan.md), end to end, with no person. It starts a clean demo instance (the packaged service
under its own database login, with a real PostgreSQL), acts through the public API as the named
people of two labs, and checks every JSON answer against `http-api.openapi.json`. A failure names
the journey and the step. Share runs in full: a steward shares one release with someone in another
lab, who finds it, downloads it and verifies every checksum; a later release stays invisible; the
steward's grant list accounts for the access; revocation stops a download in progress and every later
read. See runs as far as it is built. A journey whose capabilities are not built is reported as
pending, with the items it waits for, and never as passed.

`scripts/check-postgres.sh` runs the HTTP tests against disposable PostgreSQL, including a real Ember server/client, correction and retry, exact bytes, fixed-release sharing, frozen selections, invalid requests, stale authenticated contexts, chunk-boundary revocation and recovery credential invalidation. The ordinary suite checks the strict JSON and query grammar.

The current engineering priority is the [scientific core](scientific-core.md). A later identity adapter will need: verified issuer/subject bindings, account lifecycle and membership, authentication assurance and recovery reconciliation. Full-dataset archive delivery, browser sessions, audit/metrics endpoints, deployment TLS/rate limits and large-response pagination are not part of this HTTP profile.

Protocol reference: [RFC 6750 bearer-token usage](https://www.rfc-editor.org/rfc/rfc6750). The adapter uses the [http4s 0.23 DSL](https://http4s.org/v0.23/docs/dsl.html); the application pins 0.23.30.

Release relationship evidence distinguishes JSON field declarations from companion-selection rules. Companion evidence includes the selected path, matching entities and applicable hierarchy; `evidenceVersion` identifies the encoding. Supported companion replacements use the corrections endpoint or the application API.

Candidate and release assessments include `checks`: each exposes a versioned rule, target, exact input roles/paths/digests/sizes, observed facts and findings. DWI checks expose gradient counts, header facts and numeric policy. These observations are separate from authored/effective metadata; empty historical checks mean no such recorded assessment.

The MRI event profile uses the same assessment `checks` representation: table/image/metadata inputs, event and missing-value counts, effective timing fields with origins, and regular/variable/unavailable timing context. `EventsOutsideWindow` and unavailable-context findings are warnings; table syntax/value errors and inconsistent supplied timing block admission. Behavioural event checks use table/metadata evidence without inventing an image or acquisition clock.
