package sanctity.application

import sanctity.kernel.*
import java.nio.charset.StandardCharsets.UTF_8
import java.text.Normalizer
import java.util.{Base64, Locale}

/** Bounded, authorized directory pages (F05.1, ADR 001 "Pagination").
  *
  * Callers pass only rows the current principal may discover. Filtering, ordering, totals and cursors are computed on
  * that projection, so nothing hidden can shape a count or a position. A cursor names its principal, directory and
  * query, the last key returned and a digest of the caller's whole matching listing: every visible name and
  * identifier, in order. Each later page recomputes the listing under current policy; if an entry appeared,
  * disappeared or was renamed, the page is an explicit restart conflict rather than a page drawn from the old
  * listing. The cursor holds no secret: altering it only moves within the caller's own authorized rows.
  */
object Directory:
  val maxLimit = 100
  val defaultLimit = 25

  /** One case folding for search and order, independent of the server's locale and of how a name was composed. */
  private[application] def fold(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC).toLowerCase(Locale.ROOT)

  final case class Query(text: Option[String], limit: Int):
    def matches(name: String): Boolean = text.forall(t => fold(name).contains(t))
    /** The words of the query, already folded. A search over several fields requires each of them. */
    def terms: Vector[String] = text.toVector.flatMap(_.split("[\\s\\p{Z}]+").toVector).filter(_.nonEmpty).distinct
  object Query:
    def from(text: Option[String], limit: Option[Int]): Either[Problem, Query] =
      val q = text.map(t => fold(t.trim)).filter(_.nonEmpty)
      for
        _ <- Either.cond(q.forall(_.length <= 200), (), Problem.Unsupported("search text exceeds 200 characters"))
        n = limit.getOrElse(defaultLimit)
        _ <- Either.cond(n >= 1 && n <= maxLimit, (), Problem.Unsupported(s"limit must be 1 to $maxLimit"))
      yield Query(q, n)
  final case class Page[A](items: Vector[A], total: Int, next: Option[String])

  private val enc = Base64.getUrlEncoder.withoutPadding
  private val dec = Base64.getUrlDecoder
  private def field(s: String) = enc.encodeToString(s.getBytes(UTF_8))
  private def unfield(s: String) = new String(dec.decode(s), UTF_8)
  private val invalid = Problem.Unsupported("invalid directory cursor")

  /** `name` orders and is searched (only visible names); `id` breaks ties so the order is total.
    *
    * The digest covers each matching row's name as displayed and its identifier, in listing order. A digest of the
    * identifiers alone let a rename that kept the order pass unnoticed: the renamed row then sorted after its own
    * old key and was returned twice (ARC03).
    */
  def page[A](principal: PrincipalId, directory: String, query: Query, cursor: Option[String], visible: Vector[A])(
      name: A => String, id: A => String): Either[Problem, Page[A]] =
    val key = (a: A) => (fold(name(a)), id(a))
    val matching = visible.filter(a => query.matches(name(a))).sortBy(key)
    paged(principal, directory, query, cursor, matching, key,
      Digest.framed("sanctity.directory-listing.v2", matching.flatMap(a => Vector(name(a), id(a)))).value)

  /** A search over several fields of the rows the caller may see (SEE3). Every word of the query must occur in the
    * row's name or in one of its other fields. Rows whose name holds every word come first; within each group the
    * order is by name, then identifier. An empty query lists every row by name.
    *
    * The cursor's digest covers each matching row's group, name and identifier in order, so a row that moves between
    * groups, appears, disappears or is renamed restarts the listing instead of being skipped or returned twice.
    */
  def search[A](principal: PrincipalId, directory: String, query: Query, cursor: Option[String], visible: Vector[A])(
      name: A => String, id: A => String, fields: A => Vector[String]): Either[Problem, Page[A]] =
    val terms = query.terms
    val ranked = visible.flatMap { a =>
      val shown = fold(name(a))
      val rest = fields(a).map(fold)
      Option.when(terms.forall(t => shown.contains(t) || rest.exists(_.contains(t))))((if terms.forall(shown.contains) then "0" else "1", a))
    }
    // The group is the first character of the first key part, so it decides the order before any name does.
    val key = (r: (String, A)) => (r._1 + fold(name(r._2)), id(r._2))
    val matching = ranked.sortBy(key)
    paged(principal, directory, query, cursor, matching, key,
      Digest.framed("sanctity.search-listing.v1", matching.flatMap(r => Vector(r._1, name(r._2), id(r._2)))).value)
      .map(p => Page(p.items.map(_._2), p.total, p.next))

  private def paged[A](principal: PrincipalId, directory: String, query: Query, cursor: Option[String], matching: Vector[A],
      key: A => (String, String), digest: String): Either[Problem, Page[A]] =
    val scope = Vector(principal.render, directory, query.text.getOrElse(""), query.limit.toString)
    for
      after <- cursor match
        case None => Right(None)
        case Some(c) =>
          for
            parts <- scala.util.Try(unfield(c).split("\n", -1).toVector.map(unfield)).toOption.toRight(invalid)
            _ <- Either.cond(parts.size == 8 && parts.head == "v1", (), invalid)
            _ <- Either.cond(parts.slice(1, 5) == scope, (), Problem.Unsupported("cursor belongs to another principal, directory or query"))
            _ <- Either.cond(parts(7) == digest, (), Problem.Conflict("directory changed since the first page; restart"))
          yield Some(parts(5) -> parts(6))
      rest = after.fold(matching)(k => matching.dropWhile(a => Ordering[(String, String)].lteq(key(a), k)))
      items = rest.take(query.limit)
      next = Option.when(rest.size > items.size)(items.last).map { last =>
        val (n, i) = key(last)
        field((Vector("v1") ++ scope ++ Vector(n, i, digest)).map(field).mkString("\n"))
      }
    yield Page(items, matching.size, next)
