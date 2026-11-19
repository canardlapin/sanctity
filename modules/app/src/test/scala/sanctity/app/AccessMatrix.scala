package sanctity.app

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.jawn.JawnParser
import sanctity.kernel.*
import java.nio.charset.StandardCharsets.UTF_8

/** CORE5: what each kind of caller can and cannot see through every route that returns data.
  *
  * The table in `rows` is written by hand from the policy (ADR 002 as amended by ADR 005, and the API guide). It is
  * not derived from the implementation: each cell states the outcome and the fields a caller of that standing may
  * see. The same table runs through HTTP against the reference catalog and against PostgreSQL. A world that cannot
  * express a standing or a route (the reference catalog has no organization) leaves it out; it never changes a cell.
  *
  * Canary words live in what each standing must not learn. No answer given to a standing may contain one.
  */
object AccessMatrix:
  enum Standing:
    /** Holds nothing on the dataset. */
    case NoAccess
    /** May discover the whole dataset, and no more. */
    case Discovers
    /** May discover it and read its metadata. */
    case ReadsMetadata
    /** May discover it, read its metadata and read its files. */
    case ReadsContent
    /** Holds the older release alone, to discover and read in full. */
    case FixedRelease
    /** Belongs to the lab and reads the project. The dataset is open only to named people, so this opens nothing in it. */
    case ProjectMember
    /** The dataset's steward, with no role in its project. */
    case Steward
    /** Held what ReadsContent holds, until the grant expired. */
    case ExpiredGrant
    /** Held what ReadsContent holds, until the grant was revoked. */
    case RevokedGrant
    /** Holds what ReadsContent holds, on an account that has been disabled. */
    case Disabled

  /** The organization around the dataset, where the world has one. `bundle` is a release of the open dataset that is
    * another person's private bundle; `bundleWord` occurs only in its catalog record.
    */
  final case class Organization(open: DatasetId, openHead: ReleaseId, project: ProjectId, projectName: String, lab: LabId,
      upload: String, move: String, bundle: ReleaseId, bundleWord: String)

  /** What a world provides so the rows can address it. `older` precedes `head`, the current release.
    * `label`, `olderWord` and `headWord` are canaries: the steward's label, and a word that occurs only in that
    * release's catalog record. `subject` is another person, known on the dataset, who is none of the callers.
    */
  final case class World(target: DatasetId, older: ReleaseId, head: ReleaseId, label: String, olderWord: String, headWord: String,
      file: RelPath, fileBytes: Array[Byte], described: RelPath, candidate: CandidateId, selection: String, select: Json,
      subject: PrincipalId, organization: Option[Organization])

  /** `{me}` in a path stands for the caller's own identifier. */
  final case class Call(method: String, path: String, body: Option[Json] = None):
    def by(caller: PrincipalId): Call = copy(path = path.replace("{me}", caller.render))
  final case class Answer(status: Int, body: Array[Byte]):
    lazy val text: String = new String(body, UTF_8)
    lazy val json: Json = new JawnParser().parse(text).getOrElse(Json.Null)

  sealed trait Expect
  /** The uniform answer: 404 with a code and nothing else. An absent resource answers the same way. */
  case object Hidden extends Expect
  /** The credential itself is refused: 401. */
  case object Refused extends Expect
  /** A listing with no entries and a total of zero. */
  case object NoEntries extends Expect
  /** A successful answer whose visible fields are stated. */
  final case class Sees(what: String)(val holds: Json => Boolean) extends Expect
  /** A successful download whose bytes are checked. */
  final case class Downloads(what: String)(val holds: Array[Byte] => Boolean) extends Expect

  /** `route` is the dispatcher's pattern, with `{}` for each identifier. `signIn` marks a route that exists only when
    * institutional sign-in is configured.
    */
  final case class Row(route: String, name: String, call: Call, cells: Map[Standing, Expect], organization: Boolean = false, signIn: Boolean = false)

  import Standing.*
  private def row(route: String, name: String, call: Call, organization: Boolean = false, signIn: Boolean = false)(none: Expect, discovers: Expect,
      metadata: Expect, content: Expect, fixed: Expect, member: Expect, steward: Expect, lapsed: Expect): Row =
    // Disablement overrides stewardship, memberships, grants, credentials and sessions (ADR 002): nothing is answered.
    Row(route, name, call, Map(NoAccess -> none, Discovers -> discovers, ReadsMetadata -> metadata, ReadsContent -> content, FixedRelease -> fixed,
      ProjectMember -> member, Steward -> steward, ExpiredGrant -> lapsed, RevokedGrant -> lapsed, Disabled -> Refused), organization, signIn)

  // ---------- reading an answer ----------
  private def at(j: Json, path: String*): Json = path.foldLeft(j)((x, k) => x.hcursor.downField(k).focus.getOrElse(Json.Null))
  private def str(j: Json, path: String*): Option[String] = at(j, path*).asString
  private def items(j: Json): Vector[Json] = at(j, "items").asArray.getOrElse(Vector.empty)
  private def count(j: Json): Option[Int] = at(j, "total").asNumber.flatMap(_.toInt)
  private def keys(j: Json): Set[String] = j.asObject.fold(Set.empty[String])(_.keys.toSet)
  private def absent(j: Json, path: String*): Boolean = at(j, path*).isNull

  def rows(w: World): Vector[Row] =
    val (d, r1, r2) = (w.target.render, w.older.render, w.head.render)
    def get(path: String) = Call("GET", path)
    def release(r: String) = s"/v1/datasets/$d/releases/$r"

    // A release as its readers see it. History (why it changed, and its parent) is dataset-wide information, and the
    // people who curated it are named only to those who may propose or manage access.
    def releaseSeen(r: String, parent: Option[String], history: Boolean, curators: Boolean) =
      Sees(s"the release${if history then ", its history" else " alone"}${if curators then " and its curators" else ""}") { j =>
        str(j, "ref", "release").contains(r) && str(j, "ref", "dataset").contains(d) && str(j, "parent") == parent &&
          absent(j, "provenance") != history && (!history || absent(j, "provenance", "acceptedBy") != curators)
      }
    val record = (word: String) => Sees("what the release says about itself, and nothing about its files") { j =>
      keys(j) == Set("kind", "title", "description", "descriptionFrom", "creators", "keywords", "dataTypes", "license", "identifiers") &&
        str(j, "description").exists(_.contains(word))
    }
    val bytes = Downloads("the file's bytes")(java.util.Arrays.equals(_, w.fileBytes))
    val archive = Downloads("the release as one archive")(b => b.length > 4 && b(0) == 'P' && b(1) == 'K')
    def found(release: Option[String], access: String) = Sees(s"one study, ${release.fold("as a whole")(_ => "as that release")}, $access, with no project") { j =>
      count(j).contains(1) && items(j).map(e => (str(e, "dataset"), str(e, "release"), str(e, "access"), absent(e, "project"), absent(e, "lab"))) ==
        Vector((Some(d), release, Some(access), true, true))
    }
    def shared(release: Option[String]) = Sees(s"one share: the dataset${release.fold("")(_ => ", that release")} and its label") { j =>
      count(j).contains(1) && items(j) == Vector(Json.obj("dataset" -> Json.fromString(d), "release" -> release.fold(Json.Null)(Json.fromString),
        "label" -> Json.fromString(w.label)))
    }
    val selected = Sees("the selection's size and the releases it covers")(j => str(j, "id").contains(w.selection) && at(j, "releases").asArray.exists(_.size == 1))
    val hits = Sees("the selection's hits")(j => str(j, "id").contains(w.selection) && at(j, "hits").isArray)

    val always = Vector(
      row("GET /v1/me", "who am I", get("/v1/me"))(
        none = Sees("their own identifier")(j => keys(j) == Set("principal")), discovers = Sees("their own identifier")(j => keys(j) == Set("principal")),
        metadata = Sees("their own identifier")(j => keys(j) == Set("principal")), content = Sees("their own identifier")(j => keys(j) == Set("principal")),
        fixed = Sees("their own identifier")(j => keys(j) == Set("principal")), member = Sees("their own identifier")(j => keys(j) == Set("principal")),
        steward = Sees("their own identifier")(j => keys(j) == Set("principal")), lapsed = Sees("their own identifier")(j => keys(j) == Set("principal"))),
      // Listing the current release needs dataset-wide metadata access. A fixed share cannot learn the head.
      row("GET /v1/datasets/{}", "the dataset and its current release", get(s"/v1/datasets/$d"))(
        none = Hidden, discovers = Hidden,
        metadata = Sees("its identifier and current release")(_ == Json.obj("id" -> Json.fromString(d), "head" -> Json.fromString(r2))),
        content = Sees("its identifier and current release")(_ == Json.obj("id" -> Json.fromString(d), "head" -> Json.fromString(r2))),
        fixed = Hidden, member = Hidden,
        steward = Sees("its identifier and current release")(_ == Json.obj("id" -> Json.fromString(d), "head" -> Json.fromString(r2))), lapsed = Hidden),
      row("GET /v1/datasets/{}/releases/{}", "the current release", get(release(r2)))(
        none = Hidden, discovers = Hidden, metadata = releaseSeen(r2, Some(r1), history = true, curators = false),
        content = releaseSeen(r2, Some(r1), history = true, curators = false), fixed = Hidden, member = Hidden,
        steward = releaseSeen(r2, Some(r1), history = true, curators = true), lapsed = Hidden),
      row("GET /v1/datasets/{}/releases/{}", "the older release", get(release(r1)))(
        none = Hidden, discovers = Hidden, metadata = releaseSeen(r1, None, history = true, curators = false),
        content = releaseSeen(r1, None, history = true, curators = false), fixed = releaseSeen(r1, None, history = false, curators = false),
        member = Hidden, steward = releaseSeen(r1, None, history = true, curators = true), lapsed = Hidden),
      row("GET /v1/datasets/{}/releases/{}/metadata", "one file's interpreted metadata", get(release(r1) + "/metadata?path=" + w.described.value))(
        none = Hidden, discovers = Hidden, metadata = Sees("the file's fields")(j => str(j, "path").contains(w.described.value)),
        content = Sees("the file's fields")(j => str(j, "path").contains(w.described.value)),
        fixed = Sees("the file's fields")(j => str(j, "path").contains(w.described.value)), member = Hidden,
        steward = Sees("the file's fields")(j => str(j, "path").contains(w.described.value)), lapsed = Hidden),
      // Bytes need content access to that exact release. Metadata access alone does not give them.
      row("GET /v1/datasets/{}/releases/{}/file", "one file's bytes", get(release(r1) + "/file?path=" + w.file.value))(
        none = Hidden, discovers = Hidden, metadata = Hidden, content = bytes, fixed = bytes, member = Hidden, steward = bytes, lapsed = Hidden),
      row("GET /v1/datasets/{}/releases/{}/archive", "the whole release as one archive", get(release(r1) + "/archive"))(
        none = Hidden, discovers = Hidden, metadata = Hidden, content = archive, fixed = archive, member = Hidden, steward = archive, lapsed = Hidden),
      // ADR 005: whoever may discover a release may read what it says about itself.
      row("GET /v1/datasets/{}/releases/{}/catalog", "what the older release says about itself", get(release(r1) + "/catalog"))(
        none = Hidden, discovers = record(w.olderWord), metadata = record(w.olderWord), content = record(w.olderWord), fixed = record(w.olderWord),
        member = Hidden, steward = record(w.olderWord), lapsed = Hidden),
      row("GET /v1/datasets/{}/releases/{}/catalog", "what the current release says about itself", get(release(r2) + "/catalog"))(
        none = Hidden, discovers = record(w.headWord), metadata = record(w.headWord), content = record(w.headWord), fixed = Hidden,
        member = Hidden, steward = record(w.headWord), lapsed = Hidden),
      // A candidate shows a proposed change: it needs the right to propose, and metadata access.
      row("GET /v1/candidates/{}", "a proposed change", get(s"/v1/candidates/${w.candidate.render}"))(
        none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden, member = Hidden,
        steward = Sees("the candidate")(j => str(j, "id").contains(w.candidate.render) && str(j, "dataset").contains(d)), lapsed = Hidden),
      // A selection is re-authorized against every release it covers, whoever made it.
      row("POST /v1/selections", "a query over the older release", Call("POST", "/v1/selections", Some(w.select)))(
        none = Hidden, discovers = Hidden, metadata = selected, content = selected, fixed = selected, member = Hidden, steward = selected, lapsed = Hidden),
      // The same selection read again. Someone who could not make it is reading one that another person stored.
      row("GET /v1/selections/{}", "that selection, read again", get(s"/v1/selections/${w.selection}"))(
        none = Hidden, discovers = Hidden, metadata = hits, content = hits, fixed = hits, member = Hidden, steward = hits, lapsed = Hidden))

    val organized = w.organization.toVector.flatMap { o =>
      val (open, project, lab) = (o.open.render, o.project.render, o.lab.render)
      val listed = (id: String) => Sees("that one entry")(j => count(j).contains(1) && items(j).flatMap(str(_, "id")) == Vector(id))
      Vector(
        // Only someone who manages access sees who else holds it.
        row("GET /v1/datasets/{}/grants", "who holds access", get(s"/v1/datasets/$d/grants"), organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden, member = Hidden,
          steward = Sees("each grant's recipient, scope and state, and no issuer")(j => at(j, "grants").asArray.exists(gs => gs.nonEmpty &&
            gs.forall(g => !keys(g).contains("issuer")) && gs.exists(g => str(g, "release").contains(r1)))), lapsed = Hidden),
        // The first search uses a word that occurs only in the current release, the second only in the older one.
        row("GET /v1/search", "search for a word in the current release", get("/v1/search?q=" + w.headWord), organization = true)(
          none = NoEntries, discovers = found(None, "listed"), metadata = found(None, "metadata"), content = found(None, "content"), fixed = NoEntries,
          member = NoEntries, steward = found(None, "content"), lapsed = NoEntries),
        row("GET /v1/search", "search for a word in the older release", get("/v1/search?q=" + w.olderWord), organization = true)(
          none = NoEntries, discovers = NoEntries, metadata = NoEntries, content = NoEntries, fixed = found(Some(r1), "content"), member = NoEntries,
          steward = NoEntries, lapsed = NoEntries),
        // A share appears here only when it includes discovery. Stewardship is not a share.
        row("GET /v1/me/shares", "shared with me", get("/v1/me/shares"), organization = true)(
          none = NoEntries, discovers = shared(None), metadata = shared(None), content = shared(None), fixed = shared(Some(r1)), member = NoEntries,
          steward = NoEntries, lapsed = NoEntries),
        // Why another person holds or lacks a right is for whoever manages access. Why I hold a right is mine to ask,
        // when I hold it: here, metadata access to the dataset as a whole.
        row("GET /v1/datasets/{}/access", "why someone else has access", get(s"/v1/datasets/$d/access?principal=${w.subject.render}&permission=ReadContent"),
            organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden, member = Hidden,
          steward = Sees("the decision and its bases")(j => at(j, "allowed").isBoolean && str(j, "permission").contains("ReadContent") && at(j, "bases").isArray),
          lapsed = Hidden),
        row("GET /v1/datasets/{}/access", "why I have access", get(s"/v1/datasets/$d/access?principal={me}&permission=ReadMetadata"), organization = true)(
          none = Hidden, discovers = Hidden,
          metadata = Sees("that they hold it, and on what basis")(j => at(j, "allowed").asBoolean.contains(true) && at(j, "bases").asArray.exists(_.nonEmpty)),
          content = Sees("that they hold it, and on what basis")(j => at(j, "allowed").asBoolean.contains(true) && at(j, "bases").asArray.exists(_.nonEmpty)),
          fixed = Hidden, member = Hidden,
          steward = Sees("that they hold it, and on what basis")(j => at(j, "allowed").asBoolean.contains(true) && at(j, "bases").asArray.exists(_.nonEmpty)),
          lapsed = Hidden),
        row("GET /v1/datasets/{}/recipients", "people a steward can share with", get(s"/v1/datasets/$d/recipients?q=a"), organization = true, signIn = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden, member = Hidden,
          steward = Sees("names and identifiers of people who can sign in")(j => at(j, "items").isArray), lapsed = Hidden),
        row("GET /v1/datasets/{}/placement", "where the dataset is placed and who stewards it", get(s"/v1/datasets/$d/placement"), organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden, member = Hidden,
          steward = Sees("its project, label, policy and stewards")(j => str(j, "dataset").contains(d) && str(j, "project").contains(project) &&
            str(j, "label").contains(w.label) && at(j, "stewards").asArray.exists(_.nonEmpty)), lapsed = Hidden),
        row("GET /v1/datasets/{}/inheritance", "who would gain access if the dataset were opened to its project", get(s"/v1/datasets/$d/inheritance"),
            organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden, member = Hidden,
          steward = Sees("the preview and its digest")(j => str(j, "digest").nonEmpty), lapsed = Hidden),
        // Lab and project directories list only what the caller belongs to. Dataset access alone names no project.
        row("GET /v1/labs", "my labs", get("/v1/labs"), organization = true)(
          none = NoEntries, discovers = NoEntries, metadata = NoEntries, content = NoEntries, fixed = NoEntries, member = listed(lab), steward = NoEntries, lapsed = NoEntries),
        row("GET /v1/labs/{}", "the lab", get(s"/v1/labs/$lab"), organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden,
          member = Sees("the lab, without its roster")(j => str(j, "id").contains(lab) && absent(j, "roster")), steward = Hidden, lapsed = Hidden),
        row("GET /v1/projects", "my projects", get("/v1/projects"), organization = true)(
          none = NoEntries, discovers = NoEntries, metadata = NoEntries, content = NoEntries, fixed = NoEntries, member = listed(project), steward = NoEntries,
          lapsed = NoEntries),
        row("GET /v1/projects/{}", "the project", get(s"/v1/projects/$project"), organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden,
          member = Sees("the project, without its roster")(j => str(j, "id").contains(project) && str(j, "name").contains(o.projectName) && absent(j, "roster")),
          steward = Hidden, lapsed = Hidden),
        // The member sees the project's open dataset and is not told that the restricted one exists.
        row("GET /v1/projects/{}/datasets", "the project's datasets", get(s"/v1/projects/$project/datasets"), organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden, member = listed(open), steward = Hidden, lapsed = Hidden),
        row("GET /v1/datasets/{}/releases/{}", "the open dataset's current release", get(s"/v1/datasets/$open/releases/${o.openHead.render}"), organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden,
          member = Sees("the release and its history")(j => str(j, "ref", "dataset").contains(open) && !absent(j, "provenance")), steward = Hidden, lapsed = Hidden),
        row("GET /v1/datasets/{}/releases/{}/file", "a file of the open dataset", get(s"/v1/datasets/$open/releases/${o.openHead.render}/file?path=" + w.file.value),
            organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden, member = bytes, steward = Hidden, lapsed = Hidden),
        // A private bundle stays with the person who made it. Reading its project, or holding any grant, opens none of it.
        row("GET /v1/datasets/{}/releases/{}", "another person's private bundle", get(s"/v1/datasets/$open/releases/${o.bundle.render}"), organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden, member = Hidden, steward = Hidden, lapsed = Hidden),
        row("GET /v1/datasets/{}/releases/{}/catalog", "what another person's private bundle says about itself",
            get(s"/v1/datasets/$open/releases/${o.bundle.render}/catalog"), organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden, member = Hidden, steward = Hidden, lapsed = Hidden),
        row("GET /v1/datasets/{}/releases/{}/file", "a file of another person's private bundle",
            get(s"/v1/datasets/$open/releases/${o.bundle.render}/file?path=" + w.file.value), organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden, member = Hidden, steward = Hidden, lapsed = Hidden),
        // An upload in progress belongs to the person who began it.
        row("GET /v1/uploads/{}", "an upload in progress", get(s"/v1/uploads/${o.upload}"), organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden, member = Hidden,
          steward = Sees("the upload's state")(j => str(j, "id").contains(o.upload) && str(j, "dataset").contains(d)), lapsed = Hidden),
        // A move request is shown to its requester and to those whose approval it needs. The dataset's steward is one.
        row("GET /v1/moves/{}", "a request to move the dataset", get(s"/v1/moves/${o.move}"), organization = true)(
          none = Hidden, discovers = Hidden, metadata = Hidden, content = Hidden, fixed = Hidden, member = Hidden,
          steward = Sees("the request and its access preview")(j => str(j, "id").contains(o.move) && str(j, "dataset").contains(d)), lapsed = Hidden))
    }
    always ++ organized

  /** What no answer to this standing may contain. */
  def forbidden(w: World, s: Standing): Vector[String] =
    val (d, r1, r2) = (w.target.render, w.older.render, w.head.render)
    val project = w.organization.toVector.flatMap(o => Vector(o.project.render, o.projectName))
    // Nobody in the table made the private bundle, so nobody may learn what it says.
    w.organization.toVector.map(_.bundleWord) ++ (s match
      case NoAccess | ExpiredGrant | RevokedGrant | Disabled => Vector(d, r1, r2, w.label, w.olderWord, w.headWord, w.candidate.render) ++ project
      // The member is in the project, so its name is theirs to see. Nothing of the restricted dataset is.
      case ProjectMember => Vector(d, r1, r2, w.label, w.olderWord, w.headWord, w.candidate.render)
      // Discovery names no release, no file and no project.
      case Discovers => Vector(r1, r2, w.file.value, w.described.value, w.candidate.render) ++ project
      case ReadsMetadata | ReadsContent => project
      case FixedRelease => Vector(r2, w.headWord) ++ project
      // The steward is told which project holds the dataset, by identifier, and is not told its name.
      case Steward => w.organization.toVector.map(_.projectName))

  /** Every disagreement between the table and the answers, in words. Empty when the world keeps the policy. */
  def failures(w: World, standings: Vector[Standing], signIn: Boolean, ask: (Standing, Row) => IO[Answer]): IO[Vector[String]] =
    val table = rows(w).filter(r => (w.organization.nonEmpty || !r.organization) && (signIn || !r.signIn))
    standings.flatTraverse { s =>
      table.flatTraverse { r =>
        ask(s, r).map { a =>
          val wrong = r.cells(s) match
            case Hidden => Option.when(a.status != 404 || a.text != """{"error":"not_found"}""")("the uniform 404")
            case Refused => Option.when(a.status != 401)("401")
            case NoEntries => Option.when(a.status != 200 || a.json != Json.obj("items" -> Json.arr(), "total" -> Json.fromInt(0), "next" -> Json.Null))("an empty listing")
            case e: Sees => Option.when(!(a.status == 200 || a.status == 201) || !e.holds(a.json))(e.what)
            case e: Downloads => Option.when(a.status != 200 || !e.holds(a.body))(e.what)
          val shown = if a.body.length > 4 && a.body(0) == 'P' && a.body(1) == 'K' then "(archive)" else a.text.take(300)
          val leaked = r.cells(s) match
            case _: Downloads => Vector.empty[String]
            case _ => forbidden(w, s).filter(a.text.contains)
          wrong.map(expected => s"$s, ${r.name} (${r.call.method} ${r.call.path}): expected $expected, got ${a.status} $shown").toVector ++
            leaked.map(canary => s"$s, ${r.name}: the answer contains $canary, which this standing must not learn")
        }
      }
    }

  /** The route patterns the table covers, as the dispatcher writes them. The identifiers in this world mean nothing. */
  def covered: Set[String] =
    def id[A](n: Int): Id[A] = Id[A](new java.util.UUID(0L, n.toLong))
    val path = RelPath.from("file").toOption.get
    rows(World(id(1), id(2), id(3), "label", "older", "head", path, Array.emptyByteArray, path, id(4), "selection", Json.obj(), id(5),
      Some(Organization(id(6), id(7), id(8), "project", id(9), "upload", "move", id(10), "bundle")))).map(_.route).toSet
