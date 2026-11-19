package sanctity.app

import munit.FunSuite
import sanctity.app.OrganizationAuthorityFixtures as Corpus
import sanctity.application.{Directory, StudySearch}
import sanctity.application.StudySearch.Access
import sanctity.kernel.*
import sanctity.kernel.OrganizationAuthority.{DataScope, DatasetState, GrantBasis, Lifecycle, Permission, PolicyGrant, Request, State, permits}
import java.text.Normalizer
import java.time.Instant
import java.util.Locale

/** SEE3: search over the studies a caller may discover, on the pure function behind `GET /v1/search`.
  *
  * The oracle below does not use the code under test. It asks the authority model about every dataset and every
  * release, one at a time, and matches words with plain string operations.
  */
final class StudySearchSuite extends FunSuite:
  private val now = Corpus.now
  private val people = Vector("alice", "bob", "carol", "dan", "eve", "sam", "outsider")
  private def ref(d: String, r: String) = Corpus.release(d, r)
  private val third = Corpus.dataset("D-third")
  private def name(s: String) = OrganizationName.from(s).toOption.get
  private def record(title: Option[String], description: Option[String], kind: String = CatalogRecord.Bids, creators: Vector[String] = Vector.empty,
      keywords: Vector[String] = Vector.empty, dataTypes: Vector[String] = Vector.empty): CatalogRecord =
    CatalogRecord.from(kind, title, description, None, creators, keywords, dataTypes, Some("CC0"), Vector.empty)
  private def share(id: String, who: String, d: String, r: Option[String], actions: Permission*): (GrantId, PolicyGrant) =
    val g = PolicyGrant(Corpus.id("grant/" + id), None, Corpus.principal(who), Corpus.scope(d, r), actions.toSet, Instant.EPOCH, None,
      GrantBasis.Independent, Corpus.generation)
    g.id -> g

  /** The corpus, with labels, a third dataset that has no release, and two shares that only let someone discover. */
  private val state: State =
    val base = Corpus.state
    base.copy(
      datasets = base.datasets + (third -> DatasetState(third, Set.empty, Lifecycle.Available)),
      placements = base.placements.map((d, p) => d -> p.copy(label = Some(name(if d == Corpus.dataset("D-open") then "Open memory set" else "Restricted memory set")))) +
        (third -> DatasetPlacement(third, Corpus.projectId("P-memory"), PlacementPolicy.ProjectMembers, Corpus.generation, Instant.EPOCH, Some(name("Pilot notes")))),
      grants = base.grants + share("outsider-r1", "outsider", "D-restricted", Some("R1"), Permission.Discover) +
        share("carol-whole", "carol", "D-restricted", None, Permission.Discover, Permission.ReadMetadata))

  private val records: Map[ReleaseId, CatalogRecord] = Map(
    ref("D-open", "R1") -> record(Some("Memory study"), Some("First deposit of the open set."), dataTypes = Vector("func")),
    ref("D-open", "R2") -> record(Some("Memory study"), Some("Recognition memory for faces, with fMRI."), creators = Vector("A. Tremblay"),
      keywords = Vector("faces"), dataTypes = Vector("anat", "func")),
    ref("D-restricted", "R1") -> record(Some("Memory study"), Some("Earliest restricted deposit, hippocampus only."), dataTypes = Vector("anat")),
    ref("D-restricted", "R2") -> record(Some("Memory study"), Some("Restricted cohort with entorhinal cortex segmentation."), kind = CatalogRecord.Archive,
      keywords = Vector("segmentation")))

  private def query(text: String, limit: Int = 25): Directory.Query =
    Directory.Query.from(Some(text).filter(_.nonEmpty), Some(limit)).fold(p => fail(p.toString), identity)
  private def search(who: String, q: Directory.Query, cursor: Option[String] = None, s: State = state,
      rs: Map[ReleaseId, CatalogRecord] = records): Either[Problem, Directory.Page[StudySearch.Entry]] =
    StudySearch.targets(s, Corpus.admission(who), now).flatMap(found => StudySearch.page(s, Corpus.admission(who), now, found, rs, q, cursor))
  private def found(who: String, text: String = "", s: State = state, rs: Map[ReleaseId, CatalogRecord] = records): Directory.Page[StudySearch.Entry] =
    search(who, query(text), None, s, rs).fold(p => fail(p.toString), identity)
  private val names = Map(Corpus.dataset("D-open") -> "D-open", Corpus.dataset("D-restricted") -> "D-restricted", third -> "D-third")
  private def shown(e: StudySearch.Entry): String =
    names(e.dataset) + e.release.fold("")(r => "/" + Vector("R1", "R2").find(n => ref(names(e.dataset), n) == r).get)

  // ---------- the oracle ----------
  private def fold(s: String) = Normalizer.normalize(s, Normalizer.Form.NFC).toLowerCase(Locale.ROOT)
  private final case class Expected(dataset: DatasetId, release: Option[ReleaseId], title: String, words: Vector[String])
  private def oracle(who: String, text: String, s: State, rs: Map[ReleaseId, CatalogRecord]): Vector[(DatasetId, Option[ReleaseId])] =
    val a = Corpus.admission(who)
    def discovers(d: DatasetId, r: Option[ReleaseId]) = permits(s, a, Request.Data(DataScope(d, r), Permission.Discover), now)
    val seen = s.datasets.values.toVector.flatMap { d =>
      val label = s.placements.get(d.id).flatMap(_.label).map(_.value)
      def expected(release: Option[ReleaseId], described: Option[ReleaseId]) =
        val r = described.flatMap(rs.get)
        Expected(d.id, release, r.flatMap(_.title).orElse(label).getOrElse(""), label.toVector ++ r.toVector.flatMap(x =>
          x.title.toVector ++ x.description.toVector ++ x.creators ++ x.keywords ++ x.dataTypes ++ x.identifiers ++ x.license.toVector))
      if discovers(d.id, None) then Vector(expected(None, d.head.filter(h => discovers(d.id, Some(h)))))
      else d.releases.toVector.filter(r => discovers(d.id, Some(r))).map(r => expected(Some(r), Some(r)))
    }
    val terms = fold(text).split(" ").toVector.filter(_.nonEmpty)
    seen.filter(e => terms.forall(t => e.words.exists(w => fold(w).contains(t))))
      .sortBy(e => (if terms.forall(fold(e.title).contains) then 0 else 1, fold(e.title), e.dataset.render + "/" + e.release.fold("")(_.render)))
      .map(e => e.dataset -> e.release)

  private val texts = Vector("", "memory", "MEMORY study", "faces", "cortex", "hippocampus", "segmentation", "restricted", "pilot", "cc0", "anat",
    "tremblay", "open set", "set memory", "nothing-here", "first", "earliest")

  test("every caller finds exactly what a release-by-release check of their access allows") {
    for who <- people; text <- texts do
      val got = found(who, text)
      val want = oracle(who, text, state, records)
      assertEquals(got.items.map(e => e.dataset -> e.release), want, s"$who searching '$text'")
      assertEquals(got.total, want.size, s"$who searching '$text'")
    // The corpus is not trivially empty or trivially open.
    assertEquals(found("alice").items.map(shown).toSet, Set("D-open", "D-restricted", "D-third"))
    assertEquals(found("alice").items.last.name, "Pilot notes")
    assertEquals(found("bob").items.map(shown), Vector("D-open", "D-third"))
    assertEquals(found("sam").items.map(shown), Vector("D-open", "D-third"))
    assertEquals(found("carol").items.map(shown), Vector("D-restricted"))
    assertEquals(found("outsider").items.map(shown), Vector("D-restricted/R1"))
  }

  test("a share fixed to one release is described by that release; words only in a later release find nothing") {
    // eve holds R1 of the restricted set until 20 October; the corpus clock is 14 October.
    val all = found("eve")
    assertEquals(all.items.map(e => (shown(e), e.record.flatMap(_.description))), Vector(("D-restricted/R1", Some("Earliest restricted deposit, hippocampus only."))))
    assertEquals(found("eve", "hippocampus").total, 1)
    assertEquals(found("eve", "cortex").total, 0)
    assertEquals(found("eve", "segmentation").items, Vector.empty)
    // Someone who may discover the whole dataset is shown its current release, and the earlier text finds nothing.
    assertEquals(found("alice", "cortex").items.map(shown), Vector("D-restricted"))
    assertEquals(found("alice", "hippocampus").total, 0)
    // After the share expires the entry is gone.
    val later = StudySearch.targets(state, Corpus.admission("eve"), Instant.parse("2026-10-21T00:00:00Z"))
    assertEquals(later, Right(Vector.empty))
  }

  test("hidden text never changes a caller's results, counts or page boundaries") {
    // bob reads the open set through his project role and cannot see the restricted set at all.
    val queries = texts.map(query(_)) ++ texts.map(query(_, limit = 1))
    def everything(s: State, rs: Map[ReleaseId, CatalogRecord]) = queries.map { q =>
      val first = search("bob", q, None, s, rs)
      val second = first.toOption.flatMap(_.next).map(c => search("bob", q, Some(c), s, rs))
      (first, second)
    }
    val before = everything(state, records)
    // The hidden dataset gains words, a new title that would sort first, a new label and another person's share.
    val loud = records ++ Map(
      ref("D-restricted", "R1") -> record(Some("Aardvark faces pilot"), Some("faces memory pilot open set first tremblay")),
      ref("D-restricted", "R2") -> record(Some("Aardvark faces pilot"), Some("faces memory pilot open set first tremblay anat")))
    val changed = state.copy(
      placements = state.placements.updatedWith(Corpus.dataset("D-restricted"))(_.map(_.copy(label = Some(name("Aardvark open memory set"))))),
      grants = state.grants + share("dan-whole", "dan", "D-restricted", None, Permission.Discover))
    assertEquals(everything(changed, loud), before)
    assertEquals(everything(state, records -- Vector(ref("D-restricted", "R1"), ref("D-restricted", "R2"))), before)
    // dan, who was given the share, does see the difference.
    assertNotEquals(found("dan", "aardvark", changed, loud).total, found("dan", "aardvark").total)
  }

  test("two studies with one title are both listed in a stable order and page without loss or repeat") {
    val one = query("memory study", limit = 1)
    val first = search("alice", one).toOption.get
    assertEquals(first.total, 2)
    val second = search("alice", one, first.next).toOption.get
    assertEquals((first.items ++ second.items).map(shown), Vector("D-open", "D-restricted").sortBy(n => Corpus.dataset(n).render))
    assertEquals(second.next, None)
    // bob sees one of the two and is not told there is another.
    val forBob = search("bob", one).toOption.get
    assertEquals((forBob.items.map(shown), forBob.total, forBob.next), (Vector("D-open"), 1, None))
  }

  test("every word is required; a title that holds them all comes before a description that does") {
    val rs = Map(
      ref("D-open", "R2") -> record(Some("Zebra finch song"), Some("Recordings of learned song.")),
      ref("D-restricted", "R2") -> record(Some("Auditory cortex pilot"), Some("Responses to zebra finch song in rats.")))
    assertEquals(found("alice", "zebra finch", rs = rs).items.map(shown), Vector("D-open", "D-restricted"))
    assertEquals(found("alice", "song rats", rs = rs).items.map(shown), Vector("D-restricted"))
    assertEquals(found("alice", "finch rats learned", rs = rs).total, 0)
    // Without a query everything is listed by name: the title, or the steward's label when there is no record.
    assertEquals(found("alice", rs = rs).items.map(_.name), Vector("Auditory cortex pilot", "Pilot notes", "Zebra finch song"))
    // Case and composition do not matter.
    val accented = Map(ref("D-open", "R2") -> record(Some("Caf" + 0xe9.toChar + " study"), None))
    assertEquals(found("alice", "CAFE" + 0x301.toChar, rs = accented).items.map(shown), Vector("D-open"))
  }

  test("an entry shows the project, the lab and the release only where the caller may see them") {
    def one(who: String, text: String) = found(who, text).items match
      case Vector(e) => e
      case other => fail(s"$who searching '$text' found ${other.map(shown)}")
    // alice stewards the project and administers its lab.
    val steward = one("alice", "cortex")
    assertEquals((steward.release, steward.access, steward.project.map(_.id), steward.lab.map(_.id)),
      (None, Access.Content, Some(Corpus.projectId("P-memory")), Some(Corpus.lab("L-A"))))
    assertEquals(steward.record.map(_.kind), Some(CatalogRecord.Archive))
    // bob reads the project from another lab: he sees the project, not the lab that owns it.
    val reader = one("bob", "faces")
    assertEquals((reader.release, reader.access, reader.project.map(_.id), reader.lab), (None, Access.Content, Some(Corpus.projectId("P-memory")), None))
    // carol administers the lab, so she can see the project, and was given the whole restricted set to discover and read as metadata.
    val granted = one("carol", "cortex")
    assertEquals((granted.release, granted.access, granted.project.map(_.id)), (None, Access.Metadata, Some(Corpus.projectId("P-memory"))))
    // A share fixed to a release names that release and never a project, whatever else the recipient can see.
    val fixed = one("outsider", "hippocampus")
    assertEquals((fixed.release, fixed.access, fixed.project, fixed.lab), (Some(ref("D-restricted", "R1")), Access.Listed, None, None))
    val guest = one("eve", "hippocampus")
    assertEquals((guest.release, guest.access, guest.project), (Some(ref("D-restricted", "R1")), Access.Content, None))
    // carol can see the project. Holding only a fixed share in it, she is still not told the study belongs there.
    val narrowed = state.copy(grants = state.grants - Corpus.id[GrantTag]("grant/carol-whole") + share("carol-r1", "carol", "D-restricted", Some("R1"), Permission.Discover))
    assert(permits(narrowed, Corpus.admission("carol"), Request.DiscoverProject(Corpus.projectId("P-memory")), now))
    assertEquals(found("carol", "hippocampus", narrowed).items.map(e => (shown(e), e.project, e.lab, e.access)), Vector(("D-restricted/R1", None, None, Access.Listed)))
    // A dataset with no release is found by its label.
    val empty = one("dan", "pilot")
    assertEquals((empty.dataset, empty.record, empty.name), (third, None, "Pilot notes"))
  }

  test("a listing that changes between pages restarts instead of skipping or repeating a study") {
    val one = query("song", limit = 1)
    val before = Map(
      ref("D-open", "R2") -> record(Some("Zebra finch song"), Some("Recordings.")),
      ref("D-restricted", "R2") -> record(Some("Auditory song pilot"), Some("Responses.")))
    val first = search("alice", one, rs = before).toOption.get
    assertEquals(first.items.map(shown), Vector("D-restricted"))
    // The first study's title loses the word, so it would now sort after the second and be returned again.
    val moved = before + (ref("D-restricted", "R2") -> record(Some("Auditory pilot"), Some("Responses to song.")))
    assertEquals(search("alice", one, first.next, rs = moved), Left(Problem.Conflict("directory changed since the first page; restart")))
    // A change that leaves the listing alone lets the next page through.
    val same = before + (ref("D-restricted", "R2") -> record(Some("Auditory song pilot"), Some("Responses, revised.")))
    assertEquals(search("alice", one, first.next, rs = same).map(_.items.map(shown)), Right(Vector("D-open")))
    // A cursor is bound to its caller and its words.
    assert(search("sam", one, first.next, rs = before).isLeft)
    assert(search("alice", query("zebra", limit = 1), first.next, rs = before).isLeft)
  }

  test("the excerpt is a short passage around the first word found, cut at spaces") {
    assertEquals(StudySearch.excerpt("# Memory study\n\nRecognition   memory\nfor faces.", Vector("faces")), "Memory study Recognition memory for faces.")
    val long = ("alpha " * 80) + "hippocampus volume " + ("omega " * 80)
    val passage = StudySearch.excerpt(long, Vector("hippocampus"))
    assert(passage.contains("hippocampus volume"), passage)
    assert(passage.startsWith("… ") && passage.endsWith(" …"), passage)
    assert(passage.length <= StudySearch.excerptLength + 4, passage.length.toString)
    assert(!passage.drop(2).dropRight(2).trim.split(" ").exists(w => w.nonEmpty && !Set("alpha", "omega", "hippocampus", "volume")(w)), passage)
    // No word of the query in the description: its beginning.
    val start = StudySearch.excerpt(long, Vector("absent"))
    assert(start.startsWith("alpha alpha") && start.endsWith(" …"), start)
    // A cut never splits a character outside the basic plane.
    val emoji = "a" + (new String(Character.toChars(0x1F9E0)) * 400)
    val cut = StudySearch.excerpt(emoji, Vector.empty).stripSuffix(" …")
    assert(cut.nonEmpty && !Character.isHighSurrogate(cut.last) && !Character.isLowSurrogate(cut.head), cut.length.toString)
    // The search result carries the passage for the words searched.
    val rs = records + (ref("D-open", "R2") -> record(Some("Memory study"), Some(long)))
    assert(found("bob", "hippocampus", rs = rs).items.head.excerpt.exists(_.contains("hippocampus volume")))
  }
