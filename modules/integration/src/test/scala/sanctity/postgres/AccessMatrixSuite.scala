package sanctity.postgres

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import io.circe.Json
import munit.FunSuite
import org.http4s.*
import org.typelevel.ci.CIString
import sanctity.app.{AccessMatrix, ApiServer, SyntheticFixture}
import sanctity.app.AccessMatrix.Standing
import sanctity.app.OrganizationAuthorityFixtures as Corpus
import sanctity.application.*
import sanctity.http.RepositoryHttp
import sanctity.kernel.*
import sanctity.kernel.OrganizationAuthority.{GrantBasis, Permission, PolicyGrant, Request as Policy}
import java.nio.file.Files
import java.time.Instant
import scala.concurrent.duration.*

/** CORE5 on PostgreSQL: the hand-written access matrix, through the service's own HTTP wiring, with an organization.
  * Every standing is a separate person. Nothing here states an expected answer; the table in `AccessMatrix` does.
  */
final class AccessMatrixSuite extends FunSuite:
  import Records.uuid
  override val munitTimeout = 10.minutes
  private def checked[A](v: IO[Either[Problem, A]]): IO[A] = v.flatMap(Checked.lift[IO, A])
  private def name(s: String) = OrganizationName.from(s).toOption.get
  private val issuer = "https://institution.example.test"

  private val target = Corpus.dataset("D-restricted")
  private val open = Corpus.dataset("D-open")
  private val memory = Corpus.projectId("P-memory")
  private val methods = Corpus.projectId("P-methods")
  private val labA = Corpus.lab("L-A")
  private def release(d: String, r: String) = Corpus.release(d, r)
  private val (older, head) = (release("D-restricted", "R1"), release("D-restricted", "R2"))
  private val who: Map[Standing, PrincipalId] = Standing.values.map(s => s -> Corpus.principal("matrix/" + s.toString)).toMap
  private val label = "Cohort Marigold"
  private val (olderWord, headWord, bundleWord) = ("Quillfeather", "Nightjar", "Saltmarsh")

  /** The corpus, plus one person per standing. Grants are stated in the terms the standings are defined in. */
  private val state =
    import Standing.*
    val base = Corpus.state
    val g = Corpus.generation
    def grant(s: Standing, fixed: Option[ReleaseId], expires: Option[Instant], revoked: Boolean, actions: Permission*): (GrantId, PolicyGrant) =
      val id = Corpus.id[GrantTag]("grant/matrix/" + s.toString)
      id -> PolicyGrant(id, None, who(s), OrganizationAuthority.DataScope(target, fixed), actions.toSet, Instant.EPOCH, expires, GrantBasis.Independent, g, revoked)
    val reads = Vector(Permission.Discover, Permission.ReadMetadata, Permission.ReadContent)
    val member = Corpus.id[LabMembershipTag]("member/matrix")
    val role = Corpus.id[ProjectParticipationTag]("role/matrix")
    val steward = Corpus.id[DatasetStewardshipTag]("steward/matrix")
    base.copy(
      principals = base.principals ++ who.map((s, p) => p -> OrganizationPrincipal(p, name("Matrix " + s.toString), true, g, Instant.EPOCH)),
      eligibility = base.eligibility ++ who.values.map(_ -> OrganizationAuthority.Eligibility.Local),
      memberships = base.memberships + (member -> LabMembership(member, labA, who(ProjectMember), LabRole.Member, AppointmentStatus.Active, None, g, Instant.EPOCH)),
      participations = base.participations + (role -> ProjectParticipation(role, memory, who(ProjectMember), OrganizationRole.Reader,
        ParticipationBasis.Independent, AppointmentStatus.Active, None, g, Instant.EPOCH)),
      stewardships = base.stewardships + (steward -> DatasetStewardship(steward, target, who(Steward), AppointmentStatus.Active, g, Instant.EPOCH)),
      placements = base.placements.updatedWith(target)(_.map(_.copy(label = Some(name(label))))),
      grants = base.grants + grant(Discovers, None, None, false, Permission.Discover) +
        grant(ReadsMetadata, None, None, false, Permission.Discover, Permission.ReadMetadata) + grant(ReadsContent, None, None, false, reads*) +
        grant(FixedRelease, Some(older), None, false, reads*) + grant(ExpiredGrant, None, Some(Corpus.now.minusSeconds(3600)), false, reads*) +
        grant(RevokedGrant, None, None, true, reads*) + grant(Disabled, None, None, false, reads*))

  /** Turn an accepted release into one person's private bundle of another release, as a private view records it. */
  private def makePrivate(f: PgFixture, bundle: ReleaseRef, source: ReleaseRef, owner: PrincipalId): IO[Unit] =
    import JsonCodecs.given
    val id = uuid(bundle.release)
    (for
      text <- sql"SELECT c.activity::text FROM release r JOIN candidate c ON c.id=r.candidate_id WHERE r.id=$id".query[String].unique
      activity = JsonCodecs.decode[Activity](text).toOption.get
      evidence = ProjectionEvidence(source, SelectionId(Digest.bytes("selection".getBytes)), Digest.bytes(Array.emptyByteArray), "compiler", Vector.empty)
      changed = JsonCodecs.encode(activity.copy(kind = ActivityKind.PrivateBundle, actor = owner, projection = Some(evidence)))
      n <- sql"UPDATE candidate SET activity=$changed::jsonb WHERE id=(SELECT candidate_id FROM release WHERE id=$id)".update.run
    yield assertEquals(n, 1)).transact(f.database.transactor)

  private def record(word: String) = CatalogRecord.from(CatalogRecord.Bids, Some(label), Some(s"A deposit of the cohort. $word."), None,
    Vector("A. Researcher"), Vector.empty, Vector("func"), Some("CC0"), Vector.empty)

  test("every read route answers each standing as the policy table says") {
    PostgresFixture.resource.use { f =>
      val ids = IdSource.random[IO]
      val catalog = f.database.catalog(ids)
      val credentials = f.database.credentials(ids)
      // The service's own wiring. Recipient search exists only with institutional sign-in, so that row has its own app.
      val standard = ApiServer.routes(f.database, f.system.store, ids)
      val withSignIn = new RepositoryHttp[IO](catalog, f.system.repository, credentials, organization = Some(f.database.organization),
        recipients = Some((ctx, d, q) => catalog.recipients(ctx, d, issuer, q))).app
      def send(app: HttpApp[IO], token: String, call: AccessMatrix.Call, key: Option[String] = None): IO[AccessMatrix.Answer] =
        val base = Request[IO](Method.fromString(call.method).toOption.get, Uri.unsafeFromString(call.path))
          .putHeaders(Header.Raw(CIString("Authorization"), s"Bearer $token"))
        val keyed = key.fold(base)(k => base.putHeaders(Header.Raw(CIString("Idempotency-Key"), k)))
        val request = call.body.fold(keyed)(j => keyed.withEntity(j.noSpaces).putHeaders(Header.Raw(CIString("Content-Type"), "application/json")))
        app.run(request).flatMap(r => r.body.compile.to(Array).attempt.map(b => AccessMatrix.Answer(r.status.code, b.getOrElse(Array.emptyByteArray))))
      def must(a: AccessMatrix.Answer, status: Int, what: String): Json = { assertEquals(a.status, status, s"$what: ${a.text.take(300)}"); a.json }
      def generation(a: AccessMatrix.Answer): Long = a.json.hcursor.get[Long]("generation").toOption.get
      for
        _ <- AuthoritySeed.seed(f, Corpus.Scenario(state, Corpus.now, Corpus.admission("alice"), Policy.ListSharedReleases, Json.Null))
        // The current release descends from the older one, and each says something different about itself.
        _ <- Vector("D-open", "D-restricted").traverse_ { d =>
          val (r1, r2) = (uuid(release(d, "R1")), uuid(release(d, "R2")))
          val draft = uuid(Corpus.id[DraftTag]("draft/" + release(d, "R2").render))
          val candidate = uuid(Corpus.id[CandidateTag]("candidate/" + release(d, "R2").render))
          (sql"UPDATE draft SET base=$r1 WHERE id=$draft".update.run *> sql"UPDATE candidate SET base=$r1 WHERE id=$candidate".update.run *>
            sql"UPDATE release SET parent=$r1 WHERE id=$r2".update.run).transact(f.database.transactor)
        }
        _ <- checked(catalog.backfillCatalogRecord(ReleaseRef(target, older), record(olderWord)))
        _ <- checked(catalog.backfillCatalogRecord(ReleaseRef(target, head), record(headWord)))
        // The open dataset's older release becomes alice's private bundle of the restricted dataset's older release.
        bundle = ReleaseRef(open, release("D-open", "R1"))
        _ <- checked(catalog.backfillCatalogRecord(bundle, record(bundleWord)))
        _ <- makePrivate(f, bundle, ReleaseRef(target, older), Corpus.principal("alice"))
        tokens <- Standing.values.toVector.traverse(s => checked(credentials.issue(who(s), s.toString, 3600)).map(t => s -> t.secret)).map(_.toMap)
        alice <- checked(credentials.issue(Corpus.principal("alice"), "alice", 3600)).map(_.secret)
        outsider <- checked(credentials.issue(Corpus.principal("outsider"), "outsider", 3600)).map(_.secret)
        _ <- sql"UPDATE principal SET active=false WHERE id=${uuid(who(Standing.Disabled))}".update.run.transact(f.database.transactor).map(n => assertEquals(n, 1))
        steward = tokens(Standing.Steward)
        // What the rows address: a stored selection, an upload in progress and a move request.
        select = Json.obj("releases" -> Json.arr(Json.obj("dataset" -> Json.fromString(target.render), "release" -> Json.fromString(older.render))),
          "artifacts" -> Json.obj("op" -> Json.fromString("suffix"), "value" -> Json.fromString("bold")))
        selection <- send(standard, steward, AccessMatrix.Call("POST", "/v1/selections", Some(select))).map(a => must(a, 201, "selection").hcursor.get[String]("id").toOption.get)
        note = "A note.\n".getBytes
        upload <- send(standard, steward, AccessMatrix.Call("POST", s"/v1/datasets/${target.render}/uploads", Some(Json.obj(
          "base" -> Json.fromString(head.render), "replace" -> Json.arr(), "files" -> Json.arr(Json.obj("path" -> Json.fromString("CHANGES"),
            "size" -> Json.fromInt(note.length), "sha256" -> Json.fromString(Digest.bytes(note).value)))))), Some("matrix-upload"))
          .map(a => must(a, 201, "upload").hcursor.get[String]("id").toOption.get)
        place <- send(standard, alice, AccessMatrix.Call("GET", s"/v1/datasets/${target.render}/placement")).map(generation)
        source <- send(standard, alice, AccessMatrix.Call("GET", s"/v1/projects/${memory.render}")).map(generation)
        destination <- send(standard, outsider, AccessMatrix.Call("GET", s"/v1/projects/${methods.render}")).map(generation)
        move <- send(standard, alice, AccessMatrix.Call("POST", s"/v1/datasets/${target.render}/moves", Some(Json.obj("destination" -> Json.fromString(methods.render),
          "keepLink" -> Json.False, "expected" -> Json.obj(s"placement:${target.render}" -> Json.fromLong(place),
            s"project:${memory.render}" -> Json.fromLong(source), s"project:${methods.render}" -> Json.fromLong(destination))))), Some("matrix-move"))
          .map(a => must(a, 201, "move").hcursor.downField("created").get[String]("move").toOption.get)
        file = RelPath.from("dataset_description.json").toOption.get
        bytes <- IO.blocking(Files.readAllBytes(f.root.resolve("source").resolve(file.value)))
        world = AccessMatrix.World(target, older, head, label, olderWord, headWord, file, bytes, RelPath.from(SyntheticFixture.firstImage).toOption.get,
          Corpus.id[CandidateTag]("candidate/" + head.render), selection, select, Corpus.principal("eve"),
          Some(AccessMatrix.Organization(open, release("D-open", "R2"), memory, "P-memory", labA, upload, move, bundle.release, bundleWord)))
        // The bundle's rows are not vacuous: the person who made it reads it and what it says.
        own <- send(standard, alice, AccessMatrix.Call("GET", s"/v1/datasets/${open.render}/releases/${bundle.release.render}/catalog"))
        _ = assert(own.status == 200 && own.text.contains(bundleWord), own.text.take(200))
        ownRelease <- send(standard, alice, AccessMatrix.Call("GET", s"/v1/datasets/${open.render}/releases/${bundle.release.render}"))
        _ = assertEquals(ownRelease.status, 200, ownRelease.text.take(200))
        failures <- AccessMatrix.failures(world, Standing.values.toVector, signIn = true,
          (s, row) => send(if row.signIn then withSignIn else standard, tokens(s), row.call.by(who(s))))
        _ = assert(failures.isEmpty, failures.mkString(s"\n${failures.size} cells disagree with the policy table:\n", "\n", "\n"))
        // The table is not vacuous: it has a cell for every standing of every row, and both outcomes occur in every column but the last.
        rows = AccessMatrix.rows(world)
        _ = assertEquals(rows.size, 33)
        _ = Standing.values.filter(_ != Standing.Disabled).foreach(s => assert(rows.exists(_.cells(s) == AccessMatrix.Hidden) &&
          rows.exists(r => r.cells(s).isInstanceOf[AccessMatrix.Sees]), s.toString))
      yield ()
    }.unsafeRunSync()
  }
