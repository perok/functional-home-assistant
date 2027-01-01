package fh.view.runtime

import org.typelevel.otel4s.trace.Tracer
import fh.view.telemetry.{Logging, Meters}
import fh.view.runtime.homeassistant.HaFeed
import fh.view.testkit.DumpOnTimeout

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.syntax.all.*
import fh.view.testkit.{FakeHomeAssistant, FixtureEntity}
import fs2.Stream
import fs2.concurrent.SignallingRef
import io.circe.Json

import scala.concurrent.duration.*

/** The feed's reconnect, which the functional suites cannot reach since their
  * `Connect` never closes. The split is the design: the supervisor refills the
  * store with no help from its reader, while an external subscriber's stream
  * ends with its connection and it re-subscribes off `healthy` (as
  * `SiteUpkeep.watchRegistryEvents` does). Subscriptions are not durable; see
  * `HaFeed.routingFacade`.
  */
class HaFeedSuite extends DumpOnTimeout {

  /** Closable on demand, counting how often it was established. */
  private def controllable(fake: FakeHomeAssistant) =
    for {
      closeRef <- Ref[IO].of(Option.empty[Deferred[IO, Unit]])
      uses <- SignallingRef[IO].of(0)
      connect: HaFeed.Connect = Resource.eval(
        for {
          d <- Deferred[IO, Unit]
          _ <- closeRef.set(Some(d))
          _ <- uses.update(_ + 1)
        } yield (fake, d.get) // awaitClosed completes cleanly when we fire `d`
      )
      // The fake ends this generation's subscriptions, as the real transport
      // does, and `awaitClosed` fires so the supervisor reconnects.
      drop = fake.dropConnection *> closeRef.get
        .flatMap(_.get.complete(()))
        .void
    } yield (connect, uses, drop)

  test(
    "a peer that accepts and closes at once cannot spin the reconnect loop"
  ) {
    // A clean close bypassed the backoff: the retry policy saw only raises, so
    // the loop connected, authed and closed at wire speed.
    (for {
      fake <- FakeHomeAssistant.create(
        List(FixtureEntity("light.kitchen", "off"))
      )
      closeRef <- Ref[IO].of(Option.empty[Deferred[IO, Unit]])
      instant <- Ref[IO].of(false)
      uses <- SignallingRef[IO].of(0)
      connect: HaFeed.Connect = Resource.eval(
        for {
          d <- Deferred[IO, Unit]
          _ <- closeRef.set(Some(d))
          _ <- uses.update(_ + 1)
          // The first connection stays up, since acquisition waits for its
          // opening state.
          _ <- instant.get.flatMap(now => d.complete(()).whenA(now))
        } yield (fake, d.get)
      )
      attempts <- HaFeed
        .resource(
          connect,
          tracer = Tracer.noop,
          loggerFactory = Logging.console,
          meters = Meters.noop
        )
        .use { _ =>
          for {
            _ <- instant.set(true)
            _ <- fake.dropConnection *> closeRef.get
              .flatMap(_.get.complete(()))
              .void
            _ <- IO.sleep(2.seconds)
            n <- uses.get
          } yield n
        }
      // A few attempts at a doubling 1s backoff; unthrottled it was thousands,
      // so the bound discriminates by orders of magnitude, not timing.
    } yield assert(attempts <= 6, clue = attempts)).timeout(60.seconds)
  }

  test("the store keeps being refilled across a reconnect") {
    (for {
      fake <- FakeHomeAssistant.create(
        List(FixtureEntity("light.kitchen", "off"))
      )
      (connect, uses, drop) <- controllable(fake)
      out <- HaFeed
        .resource(
          connect,
          tracer = Tracer.noop,
          loggerFactory = Logging.console,
          meters = Meters.noop
        )
        .use { feed =>
          for {
            _ <- drop
            _ <- uses.discrete.find(_ >= 2).head.compile.drain
            // The new connection's opening set is the catch-up; the store's
            // reader does nothing to make it happen.
            _ <- feed.healthy.discrete.find(identity).head.compile.drain
            _ <- fake.emit("light.kitchen", "on")
            state <- Stream
              .repeatEval(feed.store.snapshot.map(_.get("light.kitchen")))
              .metered(10.millis)
              .find(_.exists(_.state == "on"))
              .head
              .compile
              .lastOrError
              .timeout(60.seconds)
          } yield state.map(_.state)
        }
    } yield assertEquals(out, Some("on"))).timeout(60.seconds)
  }

  test(
    "an external subscriber re-subscribes on healthy and spans a reconnect"
  ) {
    (for {
      fake <- FakeHomeAssistant.create(Nil)
      (connect, uses, drop) <- controllable(fake)
      received <- Ref[IO].of(Vector.empty[Json])
      out <- HaFeed
        .resource(
          connect,
          tracer = Tracer.noop,
          loggerFactory = Logging.console,
          meters = Meters.noop
        )
        .use { feed =>
          // As SiteUpkeep.watchRegistryEvents does: one subscription per
          // connection.
          val watch = feed.healthy.discrete
            .filter(identity)
            .switchMap(_ => Stream.resource(feed.api.rawEvents("test")).flatten)
            .evalMap(j => received.update(_ :+ j))

          def delivered(j: Json) = Stream
            .repeatEval(received.get)
            .metered(10.millis)
            .find(_.contains(j))
            .head
            .compile
            .drain
            .timeout(60.seconds)

          watch.compile.drain.background.surround {
            for {
              _ <- fake.awaitEventSubscribes(1)
              _ <- fake.pushRawEvent("test", Json.fromString("one"))
              // Observe delivery before dropping: interrupting a queue-backed
              // stream can swallow an element taken but not emitted, as the real
              // transport can at a dying connection. Harmless there, since every
              // reconnect re-derives; here there is nothing to re-derive from.
              _ <- delivered(Json.fromString("one"))
              _ <- drop
              _ <- uses.discrete.find(_ >= 2).head.compile.drain
              // The re-subscribe proves the stream ended and restarted.
              _ <- fake.awaitEventSubscribes(2)
              _ <- fake.pushRawEvent("test", Json.fromString("two"))
              _ <- delivered(Json.fromString("two"))
              got <- received.get
            } yield got.toList
          }
        }
    } yield assertEquals(
      out,
      List(Json.fromString("one"), Json.fromString("two"))
    )).timeout(60.seconds)
  }

  test("the subscription is re-opened, narrowed, when the wanted set changes") {
    (for {
      fake <- FakeHomeAssistant.create(
        List(
          FixtureEntity("light.kitchen", "off"),
          FixtureEntity("sensor.unwatched", "1")
        )
      )
      (connect, _, _) <- controllable(fake)
      // Nothing is built yet, so nothing knows what matters.
      wanted <- SignallingRef[IO].of(Option.empty[Set[String]])
      asked <- HaFeed
        .resource(
          connect,
          wanted,
          tracer = Tracer.noop,
          loggerFactory = Logging.console,
          meters = Meters.noop
        )
        .use { feed =>
          for {
            _ <- fake.awaitEntitySubscribes(1)
            _ <- wanted.set(Some(Set("light.kitchen")))
            _ <- fake.awaitEntitySubscribes(2)
            // The re-subscribe's opening frame is the catch-up, as a reconnect's
            // is.
            _ <- fake.emit("light.kitchen", "on")
            _ <- Stream
              .repeatEval(feed.store.snapshot.map(_.get("light.kitchen")))
              .metered(10.millis)
              .find(_.exists(_.state == "on"))
              .head
              .compile
              .drain
            got <- fake.entitySubscriptions
          } yield got.toList
        }
    } yield assertEquals(
      asked,
      List(None, Some(List("light.kitchen")))
    )).timeout(60.seconds)
  }

  test("an empty wanted set opens no subscription at all") {
    // HA reads an empty `entity_ids` as no filter, so sending one would
    // subscribe to the whole house; declining to subscribe is the only correct
    // spelling.
    (for {
      fake <- FakeHomeAssistant.create(
        List(FixtureEntity("light.kitchen", "off"))
      )
      (connect, _, _) <- controllable(fake)
      wanted <- SignallingRef[IO].of(Option.empty[Set[String]])
      asked <- HaFeed
        .resource(
          connect,
          wanted,
          tracer = Tracer.noop,
          loggerFactory = Logging.console,
          meters = Meters.noop
        )
        .use { _ =>
          for {
            _ <- fake.awaitEntitySubscribes(1)
            _ <- wanted.set(Some(Set.empty))
            // The assertion is that nothing happens, so give a wrong
            // implementation time to subscribe.
            _ <- IO.sleep(200.millis)
            got <- fake.entitySubscriptions
          } yield got.toList
        }
    } yield assertEquals(asked, List(None))).timeout(60.seconds)
  }
}
