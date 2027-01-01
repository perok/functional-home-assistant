package fh.view.model

import api.homeassistant.ws.domain.HaUser
import cats.Eq
import io.circe.derivation.ConfiguredDecoder

/** Which HA users a dashboard admits (issue #89); HA stays the only source of
  * identity and roles. Decodes the shared `kind` discriminator, matching
  * `lib/core/access.pkl`. The build folds the site default in, so it arrives
  * resolved.
  */
enum Access extends Admits derives ConfiguredDecoder, CanEqual:

  /** No login, for a wall tablet. */
  case Public

  case Authenticated

  /** `is_owner` implies `is_admin` in HA. */
  case Admin

  /** Literal: an admin not in the list is refused, or "only these two people"
    * would be quietly untrue.
    */
  case Users(ids: List[String])

  def permits(user: Option[HaUser]): Boolean = this match
    case Public        => true
    case Authenticated => user.isDefined
    case Admin         => user.exists(_.is_admin)
    case Users(ids)    => user.exists(u => ids.contains(u.id))

  def rules: List[Access] = List(this)

object Access:
  val default: Access = Access.Authenticated

/** What a viewer is to Home Assistant, as an expression reads it
  * ([[Role.Name]]): it decides what is shown to them, where [[Access]] decides
  * what they may open.
  */
enum Role(val text: String) derives CanEqual:
  case Admin extends Role("admin")
  case User extends Role("user")

  /** Nobody logged in, on a public page. */
  case Guest extends Role("guest")

object Role:

  given Eq[Role] = Eq.fromUniversalEquals

  /** A variable only the session sets, the same one on every island. */
  val Name: String = "viewer_role"

  def of(user: Option[HaUser]): Role =
    if (Access.Admin.permits(user)) Admin
    else if (user.isDefined) User
    else Guest

/** Who gets in: one dashboard's rule, or what a page made of several asks. */
trait Admits:
  def permits(user: Option[HaUser]): Boolean

  /** Every rule in it, for saying why somebody is refused. */
  def rules: List[Access]

/** By any of `paths`, each the rules of a page's parts, which all have to
  * permit. Never "the strictest": `Admin` and `Users` have no order.
  */
final case class Admission(paths: List[List[Access]]) extends Admits
    derives CanEqual:
  def permits(user: Option[HaUser]): Boolean =
    paths.exists(_.forall(_.permits(user)))

  def rules: List[Access] = paths.flatten.distinct

/** What of the site a request is about: a page, which every island on its path
  * has to admit, or one island wherever it is shown, which a press on it is.
  */
enum Shown derives CanEqual:
  case Page(path: PagePath)
  case Island(name: String)
