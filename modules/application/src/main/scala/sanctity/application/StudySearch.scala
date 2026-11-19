package sanctity.application

import sanctity.kernel.*
import sanctity.kernel.OrganizationAuthority.{DataScope, Permission, PolicyAdmission, Request, State, permits, sharedScopes}
import java.time.Instant

/** Search over the studies a caller may discover (SEE3, ADR 005).
  *
  * A study is one entry. A caller who may discover a dataset as a whole gets one entry for it, described by the record
  * of its current release. A caller who holds only a share fixed to one release gets that release, described by its
  * own record. Nothing else is consulted: matching, counting and paging run on these entries alone, so text in another
  * release, in a hidden dataset or in a hidden project cannot change a result, a count or a page boundary.
  *
  * An entry never names the current release of a dataset, and names a project or lab only to a caller who may see it
  * and may discover the dataset as a whole. A share fixed to a release never names a project (ADR 002).
  */
object StudySearch:
  enum Access:
    /** The caller may see that the study exists, with what it says about itself. */
    case Listed
    /** The caller may also read its file-level metadata. */
    case Metadata
    /** The caller may also read its files. */
    case Content

  /** A discoverable scope and the release that describes it: the fixed release, or the dataset's current release.
    * `release` is empty when the dataset has no release this caller may discover.
    */
  final case class Target(scope: DataScope, release: Option[ReleaseId])

  /** `release` is set only for a share fixed to that release. `excerpt` is a passage of the description. */
  final case class Entry(dataset: DatasetId, release: Option[ReleaseId], label: Option[OrganizationName],
      record: Option[CatalogRecord], excerpt: Option[String], access: Access, project: Option[Project], lab: Option[Lab]):
    /** What the entry is shown and ordered as: the record's title, or the steward's label. */
    def name: String = record.flatMap(_.title).orElse(label.map(_.value)).getOrElse("")
    def id: String = dataset.render + "/" + release.fold("")(_.render)

  val excerptLength = 240

  def targets(state: State, admission: PolicyAdmission, now: Instant): Either[Problem, Vector[Target]] =
    sharedScopes(state, admission, now).map { shared =>
      def discovers(scope: DataScope) = permits(state, admission, Request.Data(scope, Permission.Discover), now)
      val whole = state.datasets.keys.toVector.filter(d => discovers(DataScope(d)))
      val fixed = shared.filter(s => s.release.nonEmpty && !whole.contains(s.dataset))
      (whole.map(d => Target(DataScope(d), state.datasets(d).head.filter(h => discovers(DataScope(d, Some(h)))))) ++
        fixed.map(s => Target(s, s.release))).sortBy(t => (t.scope.dataset.render, t.scope.release.fold("")(_.render)))
    }

  /** `records` holds the stored record of each target's release, where one exists and may be shown. */
  def entries(state: State, admission: PolicyAdmission, now: Instant, found: Vector[Target],
      records: Map[ReleaseId, CatalogRecord]): Vector[Entry] =
    def may(r: Request) = permits(state, admission, r, now)
    found.map { t =>
      val placement = state.placements.get(t.scope.dataset)
      val project = placement.filter(_ => t.scope.release.isEmpty).flatMap(p => state.projects.get(p.project))
        .filter(p => may(Request.DiscoverProject(p.id)))
      val lab = project.flatMap(p => state.labs.get(p.lab)).filter(l => may(Request.DiscoverLab(l.id)))
      val access = if may(Request.Data(t.scope, Permission.ReadContent)) then Access.Content
        else if may(Request.Data(t.scope, Permission.ReadMetadata)) then Access.Metadata else Access.Listed
      Entry(t.scope.dataset, t.scope.release, placement.flatMap(_.label), t.release.flatMap(records.get), None, access, project, lab)
    }

  def page(state: State, admission: PolicyAdmission, now: Instant, found: Vector[Target], records: Map[ReleaseId, CatalogRecord],
      query: Directory.Query, cursor: Option[String]): Either[Problem, Directory.Page[Entry]] =
    Directory.search(admission.principal, "search", query, cursor, entries(state, admission, now, found, records))(_.name, _.id, searched)
      .map(p => p.copy(items = p.items.map(e => e.copy(excerpt = e.record.flatMap(_.description).map(excerpt(_, query.terms))))))

  /** Every word the caller could read on the entry, besides its name. */
  private def searched(e: Entry): Vector[String] =
    e.label.map(_.value).toVector ++ e.record.toVector.flatMap(r =>
      r.title.toVector ++ r.description.toVector ++ r.creators ++ r.keywords ++ r.dataTypes ++ r.identifiers ++ r.license.toVector)

  /** A passage of at most `excerptLength` characters: around the first query word found in the description, or its
    * beginning. Line breaks and Markdown heading marks are flattened; cuts fall on spaces where there is one.
    */
  def excerpt(description: String, terms: Vector[String]): String =
    val flat = description.replaceAll("(?m)^\\s*#+\\s*", "").replaceAll("[\\s\\p{Z}]+", " ").trim
    if flat.length <= excerptLength then flat
    else
      val folded = Directory.fold(flat)
      // Folding can change a string's length in rare scripts. Then positions do not correspond, and the beginning is shown.
      val hit = if folded.length != flat.length then None else terms.map(folded.indexOf).filter(_ >= 0).minOption
      val from = hit.filter(_ > excerptLength * 2 / 3).fold(0)(at => math.min(at - excerptLength / 3, flat.length - excerptLength))
      val start = if from == 0 then 0 else
        val space = flat.indexOf(' ', from)
        if space >= 0 && space < from + 40 then space + 1 else if Character.isLowSurrogate(flat.charAt(from)) then from + 1 else from
      val limit = math.min(flat.length, start + excerptLength)
      val end = if limit == flat.length then limit else
        val space = flat.lastIndexOf(' ', limit)
        if space > limit - 40 then space else if Character.isHighSurrogate(flat.charAt(limit - 1)) then limit - 1 else limit
      (if start > 0 then "… " else "") + flat.substring(start, end).trim + (if end < flat.length then " …" else "")
