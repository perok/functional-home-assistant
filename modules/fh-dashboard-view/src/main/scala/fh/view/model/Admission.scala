package fh.view.model

import api.homeassistant.ws.domain.HaUser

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
