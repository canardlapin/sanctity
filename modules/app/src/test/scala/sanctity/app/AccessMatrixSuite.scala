package sanctity.app

import cats.effect.{IO, Ref, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import io.circe.Json
import munit.FunSuite
import org.http4s.*
import org.typelevel.ci.CIString
import sanctity.app.AccessMatrix.Standing
import sanctity.application.*
import sanctity.bids.BidsInterpreter
import sanctity.http.RepositoryHttp
import sanctity.kernel.*
import sanctity.objects.NativeDirectorySource
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/** CORE5 on the reference catalog, and the inventory that keeps the table complete.
  *
  * The reference catalog has plain grants and no organization. It runs the rows and the standings it can express:
  * no discovery, no project, no expiry and no account state. The cells are the same ones PostgreSQL answers to.
  */
final class AccessMatrixSuite extends FunSuite:
  private def checked[A](v: IO[Either[Problem, A]]): IO[A] = v.flatMap(Checked.lift[IO, A])
  private def key(s: String) = IdempotencyKey.from(s).toOption.get
  private def path(s: String) = RelPath.from(s).toOption.get
  private val temporary: Resource[IO, Path] = Resource.make(IO.blocking(Files.createTempDirectory("sanctity-matrix")))(root => IO.blocking {
    val walk = Files.walk(root)
    try walk.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists) finally walk.close()
  })
  private val (olderWord, headWord) = ("Quillfeather", "Nightjar")

  /** The reference catalog trusts its caller and takes no credential, while the API serves only a caller that has one.
    * This hands every call on without the credential, as a deployment does once it has verified it.
    */
  private def trusting(catalog: Catalog[IO]): Catalog[IO] =
    java.lang.reflect.Proxy.newProxyInstance(classOf[Catalog[?]].getClassLoader, Array[Class[?]](classOf[Catalog[?]]), (_, method, arguments) =>
      val passed = Option(arguments).fold(Array.empty[AnyRef])(_.map {
        case context: AccessContext => context.copy(credential = None)
        case other => other
      })
      try method.invoke(catalog, passed*)
      catch case e: java.lang.reflect.InvocationTargetException => throw e.getCause
    ).asInstanceOf[Catalog[IO]]

  test("every read route the reference catalog has answers each standing as the policy table says") {
    import Standing.*
    val standings = Vector(NoAccess, ReadsMetadata, ReadsContent, FixedRelease, Steward, RevokedGrant)
    temporary.use { root =>
      for
        _ <- SyntheticFixture.create(root.resolve("source"))
        s <- ReferenceSystem.create(root.resolve("storage"))
        // The first accepted release says one word about itself and the second another.
        words <- Ref.of[IO, Vector[String]](Vector(olderWord, headWord))
        describer = new ReleaseDescriber[IO]:
          def describe(manifest: Manifest, interpretation: Interpretation): IO[CatalogRecord] =
            words.modify(ws => (if ws.size > 1 then ws.tail else ws, ws.head)).map(word =>
              CatalogRecord.from(CatalogRecord.Bids, Some("A cohort"), Some(s"A deposit of the cohort. $word."), None, Vector.empty, Vector.empty, Vector("func"), None, Vector.empty))
        catalog = trusting(s.catalog)
        repository = new NativeRepository[IO](catalog, s.store, new BidsInterpreter[IO](s.store), IdSource.random[IO], Some(describer))
        first <- checked(repository.importNative(s.context, s.dataset.id, new NativeDirectorySource[IO](root.resolve("source"))))
        older <- checked(repository.accept(s.context, first.candidate.id, key("first")))
        second <- checked(repository.correctMetadata(s.context, older.release, path(SyntheticFixture.sharedSidecar), SyntheticFixture.correctedJson, "second release"))
        head <- checked(repository.accept(s.context, second.candidate.id, key("second")))
        people <- standings.filter(_ != Steward).traverse(st => IdSource.random[IO].next[PrincipalTag].map(st -> _)).map(_.toMap + (Steward -> s.context.principal))
        give = (st: Standing, release: Option[ReleaseId], actions: Set[Action]) => checked(s.catalog.grant(s.context, s.dataset.id, people(st), release, actions))
        _ <- give(ReadsMetadata, None, Set(Action.ReadMetadata))
        _ <- give(ReadsContent, None, Set(Action.ReadMetadata, Action.ReadContent))
        _ <- give(FixedRelease, Some(older.release.release), Set(Action.ReadMetadata, Action.ReadContent))
        revoked <- give(RevokedGrant, None, Set(Action.ReadMetadata, Action.ReadContent))
        _ <- checked(s.catalog.revoke(s.context, s.dataset.id, revoked.id))
        // A bearer token here is the standing's name. The API serves only a context that names its credential.
        authenticator = new Authenticator[IO]:
          def authenticate(bearer: String): IO[Either[Problem, AccessContext]] =
            IO.pure(Standing.values.find(_.toString == bearer).flatMap(people.get)
              .map(p => AccessContext(p, Some(Id[CredentialTag](java.util.UUID.nameUUIDFromBytes(bearer.getBytes))))).toRight(Problem.Denied))
        app = new RepositoryHttp[IO](catalog, repository, authenticator).app
        send = (st: Standing, call: AccessMatrix.Call) =>
          val base = Request[IO](Method.fromString(call.method).toOption.get, Uri.unsafeFromString(call.path))
            .putHeaders(Header.Raw(CIString("Authorization"), s"Bearer ${st.toString}"))
          val request = call.body.fold(base)(j => base.withEntity(j.noSpaces).putHeaders(Header.Raw(CIString("Content-Type"), "application/json")))
          app.run(request).flatMap(r => r.body.compile.to(Array).attempt.map(b => AccessMatrix.Answer(r.status.code, b.getOrElse(Array.emptyByteArray))))
        select = Json.obj("releases" -> Json.arr(Json.obj("dataset" -> Json.fromString(s.dataset.id.render), "release" -> Json.fromString(older.release.release.render))),
          "artifacts" -> Json.obj("op" -> Json.fromString("suffix"), "value" -> Json.fromString("bold")))
        stored <- send(Steward, AccessMatrix.Call("POST", "/v1/selections", Some(select)))
        _ = assertEquals(stored.status, 201, stored.text.take(300))
        file = path("dataset_description.json")
        bytes <- IO.blocking(Files.readAllBytes(root.resolve("source").resolve(file.value)))
        world = AccessMatrix.World(s.dataset.id, older.release.release, head.release.release, "a label this world does not have", olderWord, headWord,
          file, bytes, path(SyntheticFixture.firstImage), second.candidate.id, stored.json.hcursor.get[String]("id").toOption.get, select,
          people(ReadsContent), None)
        failures <- AccessMatrix.failures(world, standings, signIn = false, (st, row) => send(st, row.call.by(people(st))))
        _ = assert(failures.isEmpty, failures.mkString(s"\n${failures.size} cells disagree with the policy table:\n", "\n", "\n"))
        _ = assertEquals(AccessMatrix.rows(world).size, 12)
      yield ()
    }.unsafeRunSync()
  }

  // ---------- the inventory ----------
  private val repositoryRoot = Iterator.iterate(Path.of("").toAbsolutePath)(_.getParent).takeWhile(_ != null)
    .find(p => Files.isRegularFile(p.resolve("modules/http/src/main/scala/sanctity/http/RepositoryHttp.scala"))).get
  private val dispatcher = Files.readString(repositoryRoot.resolve("modules/http/src/main/scala/sanctity/http/RepositoryHttp.scala"))
  private val declared = """case (GET|POST|PUT|DELETE) -> Root((?: / (?:"[a-z0-9-]+"|[a-z]+))+) =>""".r
  /** Every route the dispatcher answers, as `METHOD /v1/a/{}/b`: a quoted segment is literal, a bare name an identifier. */
  private val routes: Vector[String] = declared.findAllMatchIn(dispatcher).toVector.map { m =>
    m.group(1) + " " + m.group(2).split(" / ").filter(_.nonEmpty).map(s => if s.startsWith("\"") then s.stripPrefix("\"").stripSuffix("\"") else "{}").mkString("/", "/", "")
  }

  /** Routes that change something. Each was read and judged to be a change, not a way to read data without one. */
  private val changes = Set(
    "POST /v1/datasets/{}/releases/{}/corrections", "POST /v1/datasets/{}/releases/{}/reassessments", "POST /v1/candidates/{}/accept",
    "POST /v1/datasets/{}/grants", "DELETE /v1/datasets/{}/grants/{}", "POST /v1/datasets/{}/uploads", "PUT /v1/uploads/{}/file",
    "POST /v1/uploads/{}/preview", "POST /v1/uploads/{}/accept", "POST /v1/datasets/{}/views", "POST /v1/projects/{}/datasets",
    "POST /v1/labs/{}/rename", "POST /v1/labs/{}/archive", "POST /v1/labs/{}/projects", "POST /v1/labs/{}/members", "POST /v1/memberships/{}/end",
    "POST /v1/projects/{}/rename", "POST /v1/projects/{}/archive", "POST /v1/projects/{}/participants", "POST /v1/participations/{}/end",
    "POST /v1/datasets/{}/stewards", "POST /v1/stewardships/{}/end", "POST /v1/datasets/{}/rename", "POST /v1/stewardships/{}/transfer",
    "POST /v1/datasets/{}/moves", "POST /v1/moves/{}/approve", "POST /v1/moves/{}/commit", "POST /v1/moves/{}/withdraw",
    "POST /v1/datasets/{}/inheritance")

  test("every route that returns data has a row in the matrix, and every other route is a recorded change") {
    // Nothing in the dispatcher escapes the pattern above: a route written another way would otherwise go uncounted.
    assertEquals(routes.size, "-> Root".r.findAllIn(dispatcher).size)
    assertEquals(routes.distinct.size, routes.size, "a route is declared twice")
    assert(routes.forall(_.contains(" /v1/")), routes.filterNot(_.contains(" /v1/")).toString)
    val reads = routes.toSet -- changes
    assertEquals(changes -- routes.toSet, Set.empty[String], "a recorded change no longer exists")
    // Every GET is a read. A read made by another method has to be in the table to be left out of `changes`.
    assertEquals(routes.filter(_.startsWith("GET ")).toSet -- reads, Set.empty[String], "a GET was recorded as a change")
    assertEquals(reads -- AccessMatrix.covered, Set.empty[String], "a route returns data and has no row in AccessMatrix.rows")
    assertEquals(AccessMatrix.covered -- reads, Set.empty[String], "the matrix has a row for a route that does not exist")
  }
