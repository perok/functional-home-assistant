package fh.view.model

import api.homeassistant.ws.domain.HaUser
import io.circe.derivation.ConfiguredDecoder

/** Which HA users a rule admits (issue #89); HA stays the only source of
  * identity and roles. Decodes the shared `kind` discriminator, matching
  * `lib/core/access.pkl`. On a dashboard it says who may open it, and in an
  * expression ([[Step.Admits]]) whom something is shown to.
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

  def permits(user: Option[HaUser]): Boolean = admits(Access.viewer(user))

  /** [[permits]], of who is looking as [[Access.Viewer]] holds them. */
  def admits(viewer: String): Boolean = this match
    case Public        => true
    case Authenticated => viewer.nonEmpty
    case Admin         => viewer.startsWith(Access.AdminMark)
    case Users(ids)    => ids.contains(viewer.drop(Access.AdminMark.length))

  def rules: List[Access] = List(this)

object Access:
  val default: Access = Access.Authenticated

  /** The variable holding who is looking, which only the session sets and only
    * a rule reads: no name an author can declare.
    */
  val Viewer: String = "_viewer"

  private val AdminMark = "admin:"
  private val OtherMark = "other:"

  /** What [[Viewer]] holds: empty for nobody logged in. */
  def viewer(user: Option[HaUser]): String =
    user.fold("")(u => (if (u.is_admin) AdminMark else OtherMark) + u.id)

/** Who gets in: one dashboard's rule, or what a page made of several asks. */
trait Admits:
  def permits(user: Option[HaUser]): Boolean

  /** Every rule in it, for saying why somebody is refused. */
  def rules: List[Access]
