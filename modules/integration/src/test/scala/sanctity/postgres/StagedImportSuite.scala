package sanctity.postgres

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import doobie.postgres.implicits.*
import io.circe.Json
import munit.FunSuite
import sanctity.app.{OperatorRefusal, RepositoryCli}
import sanctity.application.*
import sanctity.kernel.*
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*

/** IN4: the operator's `repository import`, adding a folder to a dataset's current release and stopping at a
  * candidate for review. The command's own function is called, with the options it parses.
  */
final class StagedImportSuite extends FunSuite:
  import Records.uuid
  override val munitTimeout = 5.minutes
  private def checked[A](v: IO[Either[Problem, A]]): IO[A] = v.flatMap(Checked.lift[IO, A])
  private def path(s: String) = RelPath.from(s).toOption.get
  private def run(f: PgFixture, folder: Path, key: String, options: String*): IO[Json] =
    IO.fromEither(RepositoryCli.ImportOptions.parse(options.toList)).flatMap(chosen => RepositoryCli.stagedImport(f.database,
      f.system.context.principal.render, f.system.dataset.id.render, folder.toString, f.root.resolve("storage").toString, key, chosen))
  /** What the operator is told when the command will not run. */
  private def refused(command: IO[Json]): IO[String] = command.attempt.map {
    case Left(OperatorRefusal(message)) => message
    case other => fail(s"expected a refusal the operator can read, got $other")
  }
  private def text(j: Json, field: String): Option[String] = j.hcursor.get[String](field).toOption
  private def folder(root: Path, files: (String, Array[Byte])*): IO[Path] = IO.blocking {
    files.foreach { (name, bytes) =>
      val file = root.resolve(name)
      Files.createDirectories(file.getParent)
      Files.write(file, bytes)
    }
    root
  }
  private def releases(f: PgFixture): IO[Int] =
    sql"SELECT count(*) FROM release WHERE dataset_id=${uuid(f.system.dataset.id)}".query[Int].unique.transact(f.database.transactor)
  private def head(f: PgFixture): IO[Option[String]] = checked(f.system.catalog.dataset(f.system.context, f.system.dataset.id)).map(_.head.map(_.render))
  private def candidate(f: PgFixture, staged: Json): IO[Candidate] =
    checked(f.system.catalog.candidate(f.system.context, Id.parse[CandidateTag](text(staged, "candidate").get).toOption.get))

  test("a folder is added to the current release and stops at a candidate; repeating resumes it; accepting makes one release") {
    PostgresFixture.resource.use { f =>
      val source = f.root.resolve("source")
      for
        first <- run(f, source, "first")
        r1 = text(first, "release").get
        description <- IO.blocking(Files.readAllBytes(source.resolve("dataset_description.json")))
        // The second folder repeats a file the release already holds, byte for byte, and brings one new file.
        session <- folder(f.root.resolve("session-2"), "dataset_description.json" -> description, "sourcedata/session-2/notes.txt" -> "Second session.\n".getBytes)
        staged <- run(f, session, "second", "--add", "--candidate")
        _ = assertEquals((text(staged, "base"), text(staged, "release"), text(staged, "read")),
          (Some(r1), None, Some("/v1/candidates/" + text(staged, "candidate").get)))
        still <- head(f)
        _ = assertEquals(still, Some(r1), "stopping at a candidate must not accept it")
        proposed <- candidate(f, staged)
        before <- checked(f.system.catalog.release(f.system.context, ReleaseRef(f.system.dataset.id, Id.parse[ReleaseTag](r1).toOption.get)))
        _ = assertEquals(proposed.base.map(_.render), Some(r1))
        _ = assertEquals(proposed.manifest.files.map(_.path).toSet, before.manifest.files.map(_.path).toSet + path("sourcedata/session-2/notes.txt"))
        // The repeated file keeps its identity: nothing about it changed.
        _ = assertEquals(proposed.manifest.byPath(path("dataset_description.json")), before.manifest.byPath(path("dataset_description.json")))
        _ = assert(proposed.assessment.admissible, proposed.assessment.toString)
        again <- run(f, session, "second", "--add", "--candidate")
        _ = assertEquals(again, staged)
        // A run that was killed still holds its work lease for a while. The repeat waits for it and then resumes.
        operation = uuid(Id.parse[OperationTag](text(staged, "operation").get).toOption.get)
        _ <- sql"UPDATE import_operation SET lease_token=gen_random_uuid(), lease_until=clock_timestamp()+interval '4 seconds' WHERE id=$operation"
          .update.run.transact(f.database.transactor).map(n => assertEquals(n, 1))
        started <- IO.monotonic
        afterLease <- run(f, session, "second", "--add", "--candidate")
        waited <- IO.monotonic.map(_ - started)
        _ = assertEquals(afterLease, staged)
        _ = assert(waited >= 4.seconds, waited.toString)

        // A second import while the first waits for review is refused, with the reason and the way round it.
        other <- folder(f.root.resolve("session-3"), "sourcedata/session-3/notes.txt" -> "Third session.\n".getBytes)
        waiting <- refused(run(f, other, "third", "--add", "--candidate"))
        _ = assert(waiting.contains(text(staged, "operation").get) && waiting.contains(text(staged, "candidate").get) && waiting.contains("--despite-pending"), waiting)
        alongside <- run(f, other, "third", "--add", "--candidate", "--despite-pending")
        _ = assert(text(alongside, "candidate").exists(_ != text(staged, "candidate").get))

        // Repeating the first command without --candidate accepts its candidate. Repeating again changes nothing.
        accepted <- run(f, session, "second", "--add")
        r2 = text(accepted, "release").get
        now <- head(f)
        _ = assertEquals((now, r2 != r1, text(accepted, "operation")), (Some(r2), true, text(staged, "operation")))
        repeat <- run(f, session, "second", "--add")
        asCandidate <- run(f, session, "second", "--add", "--candidate")
        _ = assertEquals((repeat, asCandidate), (accepted, accepted))
        // The other candidate was made against the release that has now been replaced. It cannot be accepted.
        stale <- run(f, other, "third", "--add", "--despite-pending").attempt
        _ = assert(stale.isLeft, stale.toString)
        total <- releases(f)
        _ = assertEquals(total, 2)
        after <- head(f)
        _ = assertEquals(after, Some(r2))
      yield ()
    }.unsafeRunSync()
  }

  test("a file that differs from the release must be named before it is replaced") {
    PostgresFixture.resource.use { f =>
      val source = f.root.resolve("source")
      val changed = """{"Name":"Synthetic study, renamed","BIDSVersion":"1.10.0","DatasetType":"raw"}""" + "\n"
      for
        first <- run(f, source, "first")
        r1 = Id.parse[ReleaseTag](text(first, "release").get).toOption.get
        session <- folder(f.root.resolve("session-2"), "dataset_description.json" -> changed.getBytes, "sourcedata/session-2/notes.txt" -> "Second session.\n".getBytes)
        unnamed <- refused(run(f, session, "second", "--add", "--candidate"))
        _ = assert(unnamed.contains("dataset_description.json") && unnamed.contains("--replace") && !unnamed.contains("notes.txt"), unnamed)
        // A change that keeps the file's size is found by its bytes.
        original <- IO.blocking(Files.readAllBytes(source.resolve("task-rest_bold.json")))
        flipped = original.updated(original.indexOf('1'.toByte), '2'.toByte)
        _ = assert(flipped.length == original.length && !java.util.Arrays.equals(flipped, original))
        subtle <- folder(f.root.resolve("session-subtle"), "task-rest_bold.json" -> flipped)
        sameSize <- refused(run(f, subtle, "subtle", "--add", "--candidate"))
        _ = assert(sameSize.contains("task-rest_bold.json"), sameSize)
        // Naming a file the folder does not change is refused too: the operator's intent and the folder disagree.
        stranger <- refused(run(f, session, "second", "--add", "--candidate", "--replace", "dataset_description.json", "--replace", "task-rest_bold.json"))
        _ = assert(stranger.contains("task-rest_bold.json") && !stranger.contains("dataset_description.json,"), stranger)
        nothing <- releases(f)
        _ = assertEquals(nothing, 1)
        staged <- run(f, session, "second", "--add", "--candidate", "--replace", "dataset_description.json")
        proposed <- candidate(f, staged)
        before <- checked(f.system.catalog.release(f.system.context, ReleaseRef(f.system.dataset.id, r1)))
        was = before.manifest.byPath(path("dataset_description.json")).asInstanceOf[Entry.File]
        is = proposed.manifest.byPath(path("dataset_description.json")).asInstanceOf[Entry.File]
        // The replaced file is the same file with new bytes.
        _ = assertEquals((is.artifact, is.blob.digest.value), (was.artifact, Digest.bytes(changed.getBytes).value))
        _ = assert(is.blob != was.blob)
      yield ()
    }.unsafeRunSync()
  }

  test("the command says what to change when it cannot run as asked") {
    PostgresFixture.resource.use { f =>
      val source = f.root.resolve("source")
      for
        empty <- refused(run(f, source, "first", "--add"))
        _ = assert(empty.contains("no release to add to"), empty)
        orphan <- IO(RepositoryCli.ImportOptions.parse(List("--replace", "README")))
        unknown <- IO(RepositoryCli.ImportOptions.parse(List("--publish")))
        _ = assert(orphan.left.exists(_.message.contains("--replace needs --add")) && unknown.left.exists(_.message.contains("--candidate")), s"$orphan $unknown")
        _ <- run(f, source, "first")
        occupied <- refused(run(f, source, "another"))
        _ = assert(occupied.contains("already has a release") && occupied.contains("--add"), occupied)
        // The first key identified a plain import. It cannot be turned into an addition.
        reused <- refused(run(f, source, "first", "--add"))
        _ = assert(reused.contains("already identifies an import") && reused.contains("new key"), reused)
        // The same key with another folder is a different import.
        elsewhere <- folder(f.root.resolve("elsewhere"), "sourcedata/notes.txt" -> "Other.\n".getBytes)
        moved <- refused(run(f, elsewhere, "first"))
        _ = assert(moved.contains("different folder"), moved)
        total <- releases(f)
        _ = assertEquals(total, 1)
      yield ()
    }.unsafeRunSync()
  }
