package api.homeassistant

/** The connection ended after a command was sent and before HA answered it, so
  * it may have run: a restart answers so.
  */
final class Unanswered(cause: Throwable | Null = null)
    extends Exception(
      "Home Assistant connection closed before it answered",
      cause
    )
