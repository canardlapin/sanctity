package sanctity.postgres

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import io.circe.Json
import io.circe.jawn.JawnParser
import munit.FunSuite
import org.http4s.*
import org.typelevel.ci.CIString
import sanctity.app.OrganizationAuthorityFixtures as Corpus
import sanctity.application.*
import sanctity.http.RepositoryHttp
import sanctity.kernel.*
import sanctity.kernel.OrganizationAuthority.Request as Policy
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.duration.*

/** SEE3: `GET /v1/search` over PostgreSQL and HTTP. A study is found by words in what it says about itself, by exactly
  * those who may discover it. Canary steps change what a caller cannot see and require byte-identical responses.
  */
final class SearchSuite extends FunSuite:
  override val munitTimeout = 5.minutes
  private def checked[A](v: IO[Either[Problem, A]]): IO[A] = v.flatMap(Checked.lift[IO, A])
  private def credentials(f: PgFixture) = f.database.credentials(IdSource.random[IO])
  private def api(f: PgFixture) = new RepositoryHttp[IO](f.system.catalog, f.system.repository, credentials(f), organization = Some(f.database.organization)).app
  private def call(f: PgFixture, method: Method, target: String, token: String, body: Option[Json] = None, key: Option[String] = None): IO[(Status, String)] =
    val base = Request[IO](method, Uri.unsafeFromString(target)).putHeaders(Header.Raw(CIString("Authorization"), s"Bearer $token"))
    val keyed = key.fold(base)(k => base.putHeaders(Header.Raw(CIString("Idempotency-Key"), k)))
    api(f).run(body.fold(keyed)(j => keyed.withEntity(j.noSpaces).putHeaders(Header.Raw(CIString("Content-Type"), "application/json"))))
      .flatMap(r => r.as[String].map(r.status -> _))
  private def json(s: String): Json = new JawnParser().parse(s).toOption.get
  private def search(f: PgFixture, token: String, words: String, more: String = ""): IO[(Status, String)] =
    call(f, Method.GET, "/v1/search?q=" + URLEncoder.encode(words, UTF_8) + more, token)
  private def items(body: String): Vector[Json] = json(body).hcursor.downField("items").focus.flatMap(_.asArray).getOrElse(Vector.empty)
  private def total(body: String): Int = json(body).hcursor.get[Int]("total").toOption.get
  private def field(j: Json, name: String): Option[String] = j.hcursor.get[Option[String]](name).toOption.flatten
  private val nothing = Status.Ok -> """{"items":[],"total":0,"next":null}"""

  private val open = Corpus.dataset("D-open")
  private val restricted = Corpus.dataset("D-restricted")
  private val memory = Corpus.projectId("P-memory")
  private def ref(d: String, r: String) = ReleaseRef(Corpus.dataset(d), Corpus.release(d, r))
  private def record(description: String, kind: String = CatalogRecord.Bids, types: Vector[String] = Vector("func")) =
    CatalogRecord.from(kind, Some("Memory study"), Some(description), None, Vector("A. Tremblay"), Vector.empty, types, Some("CC0"), Vector.empty)
  private def describe(f: PgFixture, at: ReleaseRef, r: CatalogRecord): IO[Unit] =
    checked(f.database.catalog(IdSource.random[IO]).backfillCatalogRecord(at, r)).map(stored => assert(stored, at.toString))

  private def world(f: PgFixture): IO[Map[String, String]] = for
    _ <- AuthoritySeed.seed(f, Corpus.Scenario(Corpus.state, Corpus.now, Corpus.admission("alice"), Policy.ListSharedReleases, Json.Null))
    tokens <- Vector("alice", "bob", "carol", "outsider").traverse(who =>
      checked(credentials(f).issue(Corpus.principal(who), who, 3600)).map(t => who -> t.secret))
  yield tokens.toMap
  private def grant(f: PgFixture, token: String, dataset: DatasetId, recipient: String, release: Option[ReleaseRef], actions: String*): IO[String] =
    call(f, Method.POST, s"/v1/datasets/${dataset.render}/grants", token, Some(Json.obj("recipient" -> Json.fromString(Corpus.principal(recipient).render),
      "release" -> release.fold(Json.Null)(r => Json.fromString(r.release.render)), "actions" -> Json.arr(actions.map(Json.fromString)*))))
      .map { (status, body) => assertEquals(status, Status.Created, body); json(body).hcursor.get[String]("id").toOption.get }
  private def rename(f: PgFixture, token: String, dataset: DatasetId, label: String, key: String): IO[Unit] = for
    place <- call(f, Method.GET, s"/v1/datasets/${dataset.render}/placement", token).map(x => json(x._2).hcursor.get[Long]("generation").toOption.get)
    done <- call(f, Method.POST, s"/v1/datasets/${dataset.render}/rename", token, Some(Json.obj("label" -> Json.fromString(label),
      "expected" -> Json.obj(s"placement:${dataset.render}" -> Json.fromLong(place)))), Some(key))
    _ = assertEquals(done._1, Status.Ok, done._2)
  yield ()
  /** Turn an accepted release into one person's private bundle of another release, as a private view records it. */
  private def makePrivate(f: PgFixture, bundle: ReleaseRef, source: ReleaseRef, owner: PrincipalId): IO[Unit] =
    import JsonCodecs.given
    val id = Records.uuid(bundle.release)
    (for
      text <- sql"SELECT c.activity::text FROM release r JOIN candidate c ON c.id=r.candidate_id WHERE r.id=$id".query[String].unique
      activity = JsonCodecs.decode[Activity](text).toOption.get
      evidence = ProjectionEvidence(source, SelectionId(Digest.bytes("selection".getBytes)), Digest.bytes(Array.emptyByteArray), "compiler", Vector.empty)
      changed = JsonCodecs.encode(activity.copy(kind = ActivityKind.PrivateBundle, actor = owner, projection = Some(evidence)))
      n <- sql"UPDATE candidate SET activity=$changed::jsonb WHERE id=(SELECT candidate_id FROM release WHERE id=$id)".update.run
    yield assertEquals(n, 1)).transact(f.database.transactor)

  test("a study is found by words in its description, by exactly those who may discover it") {
    PostgresFixture.resource.use { f =>
      val queries = Vector("", "memory", "memory study", "faces", "cortex", "hippocampus", "cohort", "secret", "tremblay", "anat")
      // Everything bob can ask: each query, whole and one result at a time.
      def everything(token: String) = queries.flatTraverse(q => Vector("", "&limit=1").traverse(more => search(f, token, q, more)))
      for
        t <- world(f)
        _ <- describe(f, ref("D-open", "R1"), record("First deposit of the open set."))
        _ <- describe(f, ref("D-open", "R2"), record("Recognition memory for faces, with fMRI."))
        // bob reads the open set through his project role. The restricted set is hidden from him.
        before <- everything(t("bob"))
        faces <- search(f, t("bob"), "FACES fmri")
        _ = assertEquals(faces._1, Status.Ok, faces._2)
        _ = assertEquals(items(faces._2).map(_.noSpaces), Vector(Json.obj("dataset" -> Json.fromString(open.render), "release" -> Json.Null,
          "label" -> Json.Null, "title" -> Json.fromString("Memory study"), "excerpt" -> Json.fromString("Recognition memory for faces, with fMRI."),
          "kind" -> Json.fromString("bids"), "dataTypes" -> Json.arr(Json.fromString("func")), "access" -> Json.fromString("content"),
          "project" -> Json.obj("id" -> Json.fromString(memory.render), "name" -> Json.fromString("P-memory")), "lab" -> Json.Null).noSpaces))
        // The hidden set gains records full of bob's words, a label, and a share to someone else.
        _ <- describe(f, ref("D-restricted", "R1"), record("Earliest restricted deposit, hippocampus only. faces memory secret", types = Vector("anat")))
        _ <- describe(f, ref("D-restricted", "R2"), record("Restricted cohort with entorhinal cortex segmentation. faces memory", CatalogRecord.Archive, Vector("anat")))
        _ <- rename(f, t("alice"), restricted, "Secret cohort of faces", "rename-1")
        share <- grant(f, t("alice"), restricted, "outsider", Some(ref("D-restricted", "R1")), "Discover")
        after <- everything(t("bob"))
        _ = assertEquals(after, before)
        _ = assertEquals(before.map(_._1).distinct, Vector(Status.Ok))
        nothingForBob <- search(f, t("bob"), "cortex")
        _ = assertEquals(nothingForBob, nothing)

        // alice stewards both. The whole dataset is described by its current release; the current release is not named.
        cortex <- search(f, t("alice"), "entorhinal CORTEX")
        _ = assertEquals(items(cortex._2).map(j => (field(j, "dataset"), field(j, "release"), field(j, "label"), field(j, "kind"), field(j, "access"))),
          Vector((Some(restricted.render), None, Some("Secret cohort of faces"), Some("archive"), Some("content"))))
        _ = assert(items(cortex._2).head.hcursor.downField("lab").get[String]("id").toOption.contains(Corpus.lab("L-A").render), cortex._2)
        earlier <- search(f, t("alice"), "hippocampus")
        _ = assertEquals(earlier, nothing)
        // Two studies with one title: both are listed once, one page at a time.
        first <- search(f, t("alice"), "memory study", "&limit=1")
        next = field(json(first._2), "next").get
        second <- search(f, t("alice"), "memory study", "&limit=1&cursor=" + URLEncoder.encode(next, UTF_8))
        _ = assertEquals((total(first._2), total(second._2), field(json(second._2), "next")), (2, 2, None))
        _ = assertEquals((items(first._2) ++ items(second._2)).flatMap(field(_, "dataset")), Vector(open.render, restricted.render).sorted)

        // The outsider holds R1 of the restricted set to discover, and nothing else.
        listed <- search(f, t("outsider"), "hippocampus")
        _ = assertEquals(items(listed._2).map(j => (field(j, "dataset"), field(j, "release"), field(j, "access"), j.hcursor.downField("project").focus, j.hcursor.downField("lab").focus)),
          Vector((Some(restricted.render), Some(Corpus.release("D-restricted", "R1").render), Some("listed"), Some(Json.Null), Some(Json.Null))))
        later <- search(f, t("outsider"), "cortex")
        _ = assertEquals(later, nothing)
        all <- search(f, t("outsider"), "")
        _ = assertEquals(total(all._2), 1)
        // carol administers the lab and holds nothing in the restricted set: she finds neither study.
        admin <- search(f, t("carol"), "memory")
        _ = assertEquals(admin, nothing)

        // A private bundle's record is never searched or shown, to its owner or to anyone who may discover it.
        _ <- makePrivate(f, ref("D-restricted", "R1"), ref("D-open", "R1"), Corpus.principal("alice"))
        hidden <- search(f, t("outsider"), "hippocampus")
        _ = assertEquals(hidden, nothing)
        still <- search(f, t("outsider"), "")
        _ = assertEquals(items(still._2).map(j => (field(j, "release"), field(j, "title"), field(j, "excerpt"), field(j, "label"))),
          Vector((Some(Corpus.release("D-restricted", "R1").render), None, None, Some("Secret cohort of faces"))))
        // Revoking the share removes the study from the outsider's results at once.
        revoked <- call(f, Method.DELETE, s"/v1/datasets/${restricted.render}/grants/$share", t("alice"))
        _ = assertEquals(revoked._1, Status.NoContent)
        gone <- search(f, t("outsider"), "")
        _ = assertEquals(gone, nothing)
        // Throughout, nothing changed for bob.
        end <- everything(t("bob"))
        _ = assertEquals(end, before)
      yield ()
    }.unsafeRunSync()
  }

  test("search refuses malformed requests and needs an organization") {
    PostgresFixture.resource.use { f =>
      for
        owner <- checked(credentials(f).issue(f.system.context.principal, "owner", 3600))
        // Before the organization exists there is no directory to search.
        early <- search(f, owner.secret, "memory")
        _ = assertEquals(early._1, Status.Conflict, early._2)
        t <- world(f)
        zero <- search(f, t("alice"), "memory", "&limit=0")
        long <- search(f, t("alice"), "m" * 201)
        twice <- call(f, Method.GET, "/v1/search?q=a&q=b", t("alice"))
        forged <- search(f, t("alice"), "memory", "&cursor=not-a-cursor")
        _ = assertEquals(Vector(zero, long, twice, forged).map(_._1).distinct, Vector(Status.BadRequest))
        anonymous <- api(f).run(Request[IO](Method.GET, Uri.unsafeFromString("/v1/search?q=memory")))
        _ = assertEquals(anonymous.status, Status.Unauthorized)
      yield ()
    }.unsafeRunSync()
  }
