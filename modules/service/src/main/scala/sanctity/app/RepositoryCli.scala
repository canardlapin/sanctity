package sanctity.app

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import io.circe.Json
import sanctity.application.*
import sanctity.bids.ReleaseDescriptions
import sanctity.kernel.*
import sanctity.http.ReleaseArchive
import sanctity.objects.{DirectoryExport, FileBlobStore, NativeDirectorySource}
import sanctity.postgres.PostgresDatabase
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.{Files, Path, StandardOpenOption}
import java.nio.file.attribute.PosixFilePermissions
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** Packaged trusted local operator entry point. Database credentials confer operator authority.
  * Secret arguments never appear in commands: issued tokens go to a new mode-0600 file.
  */
object RepositoryCli extends ProtectedIOApp:
  private def checked[A](f: IO[Either[Problem, A]]): IO[A] = f.flatMap(Checked.lift[IO, A])
  private def id[A](s: String): IO[Id[A]] = Checked.lift[IO, Id[A]](Id.parse[A](s))
  private def output(j: Json): IO[Unit] = IO.println(j.spaces2)
  def run(args: List[String]): IO[ExitCode] = ServiceConfiguration.exit {
    ServiceConfiguration.database(sys.env).flatMap { config =>
      PolicyClientConfiguration.database(config,sys.env).use { db =>
        command(db, args)
      }
    }
  }

  /** `add` imports against the dataset's current release. `replace` names files of that release the folder changes.
    * `candidate` stops at a candidate for review instead of accepting. `despitePending` proceeds while another
    * import's candidate is waiting for review on the same release.
    */
  private[sanctity] final case class ImportOptions(add: Boolean = false, candidate: Boolean = false, despitePending: Boolean = false,
      replace: Set[RelPath] = Set.empty)
  private[sanctity] object ImportOptions:
    def parse(arguments: List[String], seen: ImportOptions = ImportOptions()): Either[OperatorRefusal, ImportOptions] = arguments match
      case Nil => Either.cond(seen.replace.isEmpty || seen.add, seen, OperatorRefusal("--replace needs --add: only an addition to a release can replace its files."))
      case "--add" :: rest => parse(rest, seen.copy(add = true))
      case "--candidate" :: rest => parse(rest, seen.copy(candidate = true))
      case "--despite-pending" :: rest => parse(rest, seen.copy(despitePending = true))
      case "--replace" :: path :: rest => RelPath.from(path).left.map(_ => OperatorRefusal("--replace takes a path relative to the dataset."))
        .flatMap(p => parse(rest, seen.copy(replace = seen.replace + p)))
      case _ => Left(OperatorRefusal("Import options are --add, --replace PATH (repeatable), --candidate and --despite-pending."))

  private def listed(paths: Iterable[RelPath]): String =
    val sorted = paths.map(_.value).toVector.sorted
    sorted.take(20).mkString(", ") + (if sorted.size > 20 then s" and ${sorted.size - 20} more" else "")
  private def contentDigest(bytes: fs2.Stream[IO, Byte]): IO[String] =
    IO(java.security.MessageDigest.getInstance("SHA-256")).flatMap(md =>
      bytes.chunks.evalMap(c => IO(md.update(c.toArray))).compile.drain *> IO(md.digest().map("%02x".format(_)).mkString))

  /** The plan for adding a folder to the dataset's current release. A file the release already holds with the same
    * bytes stays as it is. A file whose bytes differ must be named, so a release is never changed by accident.
    */
  private def addition(catalog: Catalog[IO], ctx: AccessContext, dataset: DatasetId, source: NativeSource[IO], named: Set[RelPath]): IO[ImportPlan] =
    for
      current <- checked(catalog.dataset(ctx, dataset))
      head <- IO.fromOption(current.head)(OperatorRefusal("This dataset has no release to add to. Import the folder without --add."))
      release <- checked(catalog.release(ctx, ReleaseRef(dataset, head)))
      held = release.manifest.byPath.collect { case (path, file: Entry.File) => path -> file.blob }
      files <- source.entries.collect { case f: SourceEntry.File => f }.compile.toVector
      colliding = files.filter(f => held.contains(f.path))
      differing <- colliding.filterA(f => if held(f.path).size != f.size then IO.pure(true) else contentDigest(source.read(f)).map(_ != held(f.path).digest.value))
      unnamed = differing.map(_.path).toSet -- named
      strangers = named -- differing.map(_.path).toSet
      _ <- IO.raiseWhen(unnamed.nonEmpty)(OperatorRefusal(
        s"${unnamed.size} file(s) in the folder differ from the current release. Name each with --replace to replace it, or remove it from the folder: ${listed(unnamed)}"))
      _ <- IO.raiseWhen(strangers.nonEmpty)(OperatorRefusal(
        s"--replace names ${strangers.size} file(s) that the folder does not change in the current release: ${listed(strangers)}"))
    yield ImportPlan(Some(head), colliding.map(_.path).toSet)

  /** A run that was killed leaves its work lease held for up to a minute. A repeat waits for the lease to lapse
    * instead of failing. The journal's refusal is recognized by its wording (PostgresImportJournal.claim).
    */
  private def resuming(imports: DurableImports[IO], ctx: AccessContext, operation: OperationId, source: NativeSource[IO], publish: Boolean,
      waited: Int = 0): IO[ImportOperation] =
    imports.resume(ctx, operation, source, publish).flatMap {
      case Left(Problem.Conflict(reason)) if reason.contains("already leased") =>
        if waited >= 75 then IO.raiseError(OperatorRefusal("Another run of this import is still working. Wait for it to finish, then repeat the command."))
        else IO.println("An earlier run of this import still holds its work lease. Waiting for it to lapse.").whenA(waited == 0) *>
          IO.sleep(5.seconds) *> resuming(imports, ctx, operation, source, publish, waited + 5)
      case other => Checked.lift[IO, ImportOperation](other)
    }

  /** One staged import by the operator, as `repository import` runs it. A repeat with the same key resumes the same
    * operation under its original plan, so it never plans against a release the first run itself made.
    */
  private[sanctity] def stagedImport(db: PostgresDatabase[IO], principal: String, dataset: String, source: String, storage: String, key: String,
      options: ImportOptions): IO[Json] =
    val ids = IdSource.random[IO]
    val catalog = db.catalog(ids)
    val journal = db.journal(ids)
    for
      p <- id[PrincipalTag](principal)
      d <- id[DatasetTag](dataset)
      k <- Checked.lift[IO, IdempotencyKey](IdempotencyKey.from(key))
      ctx = AccessContext(p)
      store <- FileBlobStore.open[IO](Path.of(storage))
      repo = new NativeRepository[IO](catalog, store, ServiceInterpreters(store), ids, Some(new ReleaseDescriptions[IO](store)))
      imports = new DurableImports[IO](catalog, journal, store, repo, ids)
      native = new NativeDirectorySource[IO](Path.of(source).toAbsolutePath.normalize())
      begun <- checked(journal.find(ctx, d, k))
      plan <- begun match
        case Some(operation) =>
          IO.raiseWhen(operation.plan.base.nonEmpty != options.add)(OperatorRefusal(
            "This key already identifies an import of this dataset made " + (if operation.plan.base.nonEmpty then "with" else "without") + " --add. Repeat it the same way, or use a new key.")).as(operation.plan)
        case None =>
          for
            current <- checked(catalog.dataset(ctx, d))
            _ <- IO.raiseWhen(!options.add && current.head.nonEmpty)(OperatorRefusal(
              "This dataset already has a release. Add to it with --add, or import into a new dataset."))
            waiting <- checked(journal.awaitingReview(ctx, d))
            _ <- IO.raiseWhen(waiting.nonEmpty && !options.despitePending)(OperatorRefusal(
              s"${waiting.size} import(s) are waiting for review on this dataset's current release: " +
                waiting.map((operation, candidate) => s"operation ${operation.render} (candidate ${candidate.render})").mkString(", ") +
                ". Accepting one makes the others out of date. Have it accepted first, or pass --despite-pending."))
            plan <- if options.add then addition(catalog, ctx, d, native, options.replace) else IO.pure(ImportPlan())
          yield plan
      operation <- imports.begin(ctx, d, k, native, plan).flatMap {
        case Left(Problem.Conflict(_)) if begun.nonEmpty => IO.raiseError(OperatorRefusal(
          "This key already identifies an import of this dataset from a different folder or with different files. Use a new key."))
        case other => Checked.lift[IO, ImportOperation](other)
      }
      _ <- IO.println(s"Import operation: ${operation.id.render}")
      done <- resuming(imports, ctx, operation.id, native, publish = !options.candidate)
      result <- done.receipt match
        case Some(receipt) => IO.pure(Json.obj("dataset" -> Json.fromString(d.render), "release" -> Json.fromString(receipt.release.release.render),
          "operation" -> Json.fromString(operation.id.render)))
        case None if options.candidate =>
          IO.fromOption(done.candidate)(Failure(Problem.Integrity("import has no candidate"))).map(candidate => Json.obj(
            "dataset" -> Json.fromString(d.render), "candidate" -> Json.fromString(candidate.render), "operation" -> Json.fromString(operation.id.render),
            "base" -> done.plan.base.fold(Json.Null)(r => Json.fromString(r.render)), "read" -> Json.fromString(s"/v1/candidates/${candidate.render}"),
            "accept" -> Json.fromString("Repeat this command with the same key and without --candidate, or accept the candidate through the API.")))
        case None => IO.raiseError(Failure(Problem.Integrity("import has no acceptance receipt")))
    yield result

  private[sanctity] def command(db: PostgresDatabase[IO], args: List[String]): IO[Unit] =
    db.requireOperator *> db.checkCompatibility() *> trustedCommand(db, args)

  private def trustedCommand(db: PostgresDatabase[IO], args: List[String]): IO[Unit] =
    val ids = IdSource.random[IO]
    val catalog = db.catalog(ids)
    args match
      case "create" :: principal :: custodian :: Nil =>
        for
          p <- id[PrincipalTag](principal)
          c <- id[CustodianTag](custodian)
          ds <- catalog.create(AccessContext(p), c)
          _ <- output(Json.obj("dataset" -> Json.fromString(ds.id.render), "principal" -> Json.fromString(p.render),
            "custodian" -> Json.fromString(c.render)))
        yield ()
      case "import" :: principal :: dataset :: source :: storage :: key :: options =>
        for
          chosen <- IO.fromEither(ImportOptions.parse(options))
          result <- stagedImport(db, principal, dataset, source, storage, key, chosen)
          _ <- output(result)
        yield ()
      case "export" :: principal :: dataset :: release :: storage :: target :: Nil =>
        // One accepted release as a new directory, with the same checksum list the HTTP archive carries beside it.
        for
          p <- id[PrincipalTag](principal)
          ref <- (id[DatasetTag](dataset), id[ReleaseTag](release)).mapN(ReleaseRef.apply)
          store <- FileBlobStore.open[IO](Path.of(storage))
          repo = new NativeRepository[IO](catalog, store, ServiceInterpreters(store), ids)
          directory = Path.of(target).toAbsolutePath.normalize()
          sums = directory.resolveSibling(directory.getFileName.toString + ".sha256")
          exists <- IO.blocking(Files.exists(sums))
          _ <- Checked.lift[IO, Unit](Either.cond(!exists, (), Problem.Conflict("checksum file already exists")))
          exported <- checked(repo.release(AccessContext(p), ref))
          receipt <- checked(repo.exportFull(AccessContext(p), ref, new DirectoryExport[IO](directory)))
          _ <- IO.blocking(Files.writeString(sums, ReleaseArchive.checksums(directory.getFileName.toString, exported.manifest), StandardOpenOption.CREATE_NEW))
          _ <- output(Json.obj("dataset" -> Json.fromString(ref.dataset.render), "release" -> Json.fromString(ref.release.render),
            "directory" -> Json.fromString(directory.toString), "checksums" -> Json.fromString(sums.toString),
            "manifest" -> Json.fromString(receipt.manifest.value.value), "files" -> Json.fromInt(receipt.files),
            "directories" -> Json.fromInt(receipt.directories), "bytes" -> Json.fromLong(receipt.bytes)))
        yield ()
      case "rebuild-catalog" :: storage :: Nil =>
        // Store the catalog record of every release accepted before records were kept. The record is read from the
        // release's retained descriptor by the same function acceptance uses; existing records are never replaced.
        for
          store <- FileBlobStore.open[IO](Path.of(storage))
          describer = new ReleaseDescriptions[IO](store)
          missing <- checked(catalog.releasesWithoutCatalogRecord)
          stored <- missing.traverse(ref => checked(catalog.acceptedRelease(ref))
            .flatMap(release => describer.describe(release.manifest, release.interpretation))
            .flatMap(record => checked(catalog.backfillCatalogRecord(ref, record))))
          _ <- output(Json.obj("withoutRecord" -> Json.fromInt(missing.size), "stored" -> Json.fromInt(stored.count(identity))))
        yield ()
      case (action @ ("issue-credential" | "issue-credential-once")) :: rest =>
        val arguments = if action == "issue-credential" then None -> rest else rest match
          case operation :: tail => Some(operation) -> tail
          case _ => None -> Nil
        val (operation, values) = arguments
        val parsed = values match
          case principal :: seconds :: label :: file :: Nil => IO.pure((principal,seconds,label,file))
          case _ => IO.raiseError(new IllegalArgumentException("credential arguments required"))
        for
          values <- parsed
          (principal,seconds,label,file) = values
          p <- id[PrincipalTag](principal)
          ttl <- Checked.lift[IO, Int](seconds.toIntOption.toRight(Problem.Unsupported("invalid lifetime")))
          op <- operation.traverse(id[CredentialTag])
          credential <- checked(op.fold(db.credentials(ids).issue(p,label,ttl))(db.credentials(ids).issueOnce(_,p,label,ttl)))
          document = Json.obj("credential" -> Json.fromString(credential.id.render), "principal" -> Json.fromString(p.render),
            "expiresAt" -> Json.fromString(credential.expiresAt.toString), "durability" -> Json.fromString(credential.durability.toString), "token" -> Json.fromString(credential.secret)).spaces2 + "\n"
          written <- IO.blocking {
            val channel = FileChannel.open(Path.of(file),
              Set(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).asJava,
              PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            try
              val bytes = ByteBuffer.wrap(document.getBytes(java.nio.charset.StandardCharsets.UTF_8))
              while bytes.hasRemaining do channel.write(bytes)
              channel.force(true)
            finally channel.close()
          }.attempt
          _ <- written.fold(e => db.credentials(ids).revoke(credential.id) *> IO.raiseError[Unit](e), _ => IO.unit)
          _ <- IO.println(s"Credential ${credential.id.render} written to a new private file. Durability: ${credential.durability}. Expires: ${credential.expiresAt}")
        yield ()
      case "bind-identity" :: principal :: issuer :: subject :: name :: Nil =>
        id[PrincipalTag](principal).flatMap(p => checked(db.browserIdentities.bind(p,issuer,subject,name)))
      case "unbind-identity" :: principal :: issuer :: subject :: Nil =>
        id[PrincipalTag](principal).flatMap(p => checked(db.browserIdentities.unbind(p,issuer,subject)))
      case "revoke-credential" :: credential :: Nil =>
        id[CredentialTag](credential).flatMap(c => checked(db.credentials(ids).revokeAcknowledged(c)))
          .flatMap(d => IO.println(s"Credential revoked. Durability: $d."))
      case _ => IO.raiseError(new IllegalArgumentException(
        "RepositoryCli create PRINCIPAL CUSTODIAN | import PRINCIPAL DATASET SOURCE STORAGE KEY [--add] [--replace PATH]... [--candidate] [--despite-pending] | " +
        "export PRINCIPAL DATASET RELEASE STORAGE NEW_DIRECTORY | rebuild-catalog STORAGE | " +
        "issue-credential PRINCIPAL SECONDS LABEL NEW_FILE | issue-credential-once OPERATION_ID PRINCIPAL SECONDS LABEL NEW_FILE | revoke-credential CREDENTIAL_ID | " +
        "bind-identity PRINCIPAL ISSUER SUBJECT DISPLAY_NAME | unbind-identity PRINCIPAL ISSUER SUBJECT"))
