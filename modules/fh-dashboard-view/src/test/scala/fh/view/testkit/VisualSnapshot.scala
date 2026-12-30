package fh.view.testkit

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

/** PNG snapshots for the component visual suite, compared with two measured
  * slacks and no more (ADR 0009): [[Threshold]] ignores a channel step or two,
  * and [[MaxDiffRatio]] a few anti-aliased edge pixels, the two ways CI was
  * seen to render an unchanged page differently. Both are far below the real
  * regressions the old 0.3% budget let through.
  *
  * The baseline is CI's render: a local one records this machine's
  * rasterization. Let CI fail and take its `.actual.png` from the artifact.
  */
object VisualSnapshot {

  private val snapshotDir =
    os.pwd / "modules" / "fh-dashboard-view" / "src" / "test" / "resources" / "visual-snapshots"

  /** CI sets `FH_VISUAL_FAILURES_DIR` and uploads it, from a step before any
    * sbt one, since this runs in the sbt server and inherits whichever client
    * started it. The fallback under `target` assumes `os.pwd` is the repo root.
    */
  private val failureDir =
    sys.env
      .get("FH_VISUAL_FAILURES_DIR")
      .map(os.Path(_, os.pwd))
      .getOrElse(
        os.pwd / "modules" / "fh-dashboard-view" / "target" / "visual-failures"
      )

  /** A YIQ distance of 3.5: the gradient behind a hue slider's pill came back a
    * channel step off on 77 pixels in one run of four. Pixelmatch's default,
    * 0.1, hid a removed 1px hairline (a channel delta of 31, distance ~485).
    */
  private val Threshold = 0.01

  private val SkipAntiAliased = false

  /** A button or badge edge flips between two anti-aliasings on 6–7 pixels in
    * about half the runs (0.03% of a card at most); #527's badge regression was
    * 0.5–0.8% of one.
    */
  private val MaxDiffRatio = 0.001

  private val MaxDimDelta = 0

  /** Its own gate: sharing `FH_UPDATE_SNAPSHOTS` meant the routine wire
    * rebaseline silently rewrote these.
    */
  private def updating: Boolean =
    sys.env.get("FH_UPDATE_VISUAL_SNAPSHOTS").contains("1") ||
      sys.props.get("FH_UPDATE_VISUAL_SNAPSHOTS").contains("1")

  private def decode(bytes: Array[Byte]): BufferedImage =
    ImageIO.read(new ByteArrayInputStream(bytes))

  /** The snapshots in the folder `dir`, named as [[check]] does within it. */
  def names(dir: String): List[String] =
    if (!os.isDir(snapshotDir / dir)) Nil
    else
      os.list(snapshotDir / dir).filter(_.ext == "png").map(_.baseName).toList

  /** `name` may be in a folder, `gauges/gauge-1`; `maxDiffRatio` loosens the
    * budget for one snapshot, should a part of it ever render differently
    * between runs.
    */
  def check(
      name: String,
      actual: Array[Byte],
      maxDiffRatio: Double = MaxDiffRatio
  ): Unit = {
    val file = snapshotDir / os.SubPath(s"$name.png")
    if (updating) {
      os.makeDir.all(file / os.up)
      os.write.over(file, actual)
    } else if (!os.exists(file)) {
      // A new baseline has no before/after pair, so the only portable way to
      // mint one is to let CI take the shot and commit what it uploaded.
      os.makeDir.all(failed(name, "actual") / os.up)
      os.write.over(failed(name, "actual"), actual)
      throw new AssertionError(
        s"missing visual snapshot $file — $name.actual.png written to " +
          s"$failureDir. Commit THAT file as the baseline (CI's copy is the " +
          "portable one), or regenerate locally with " +
          "`sbt dashboardVisualSnapshotsUpdate` if this machine is the reference."
      )
    } else
      compare(
        name,
        os.read.bytes(file),
        actual,
        "If intended, regenerate with `sbt dashboardVisualSnapshotsUpdate`.",
        maxDiffRatio
      )
  }

  /** Two pictures that must be the same, by [[check]]'s measure. Both are
    * written out when they are not, since only the eye can judge the diff.
    */
  def compare(
      name: String,
      expected: Array[Byte],
      actual: Array[Byte],
      hint: String = "",
      maxDiffRatio: Double = MaxDiffRatio
  ): Unit =
    difference(expected, actual, maxDiffRatio).foreach { reason =>
      os.makeDir.all(failed(name, "actual") / os.up)
      os.write.over(failed(name, "expected"), expected)
      os.write.over(failed(name, "actual"), actual)
      throw new AssertionError(
        s"the picture $name.png differs ($reason). Both are in $failureDir " +
          s"($name.expected.png / $name.actual.png). $hint"
      )
    }

  private def failed(name: String, which: String): os.Path =
    failureDir / os.SubPath(s"$name.$which.png")

  private def difference(
      expected: Array[Byte],
      actual: Array[Byte],
      maxDiffRatio: Double
  ): Option[String] = {
    val expectedImg = decode(expected)
    val actualImg = decode(actual)
    val dw = math.abs(expectedImg.getWidth - actualImg.getWidth)
    val dh = math.abs(expectedImg.getHeight - actualImg.getHeight)
    if (dw > MaxDimDelta || dh > MaxDimDelta)
      Some(
        s"dimensions ${expectedImg.getWidth}x${expectedImg.getHeight} -> " +
          s"${actualImg.getWidth}x${actualImg.getHeight}"
      )
    else {
      val w = math.min(expectedImg.getWidth, actualImg.getWidth)
      val h = math.min(expectedImg.getHeight, actualImg.getHeight)
      val expectedCrop = expectedImg.getSubimage(0, 0, w, h)
      val actualCrop = actualImg.getSubimage(0, 0, w, h)
      val total = w * h
      val diff = Pixelmatch.diffPixels(
        expectedCrop,
        actualCrop,
        Threshold,
        SkipAntiAliased
      )
      val budget = math.floor(total * maxDiffRatio).toInt
      Option.when(diff > budget)(
        f"$diff differing pixels of $total (${diff.toDouble / total * 100}%.3f%%), " +
          f"over the ${maxDiffRatio * 100}%.1f%% budget"
      )
    }
  }
}

/** A port of mapbox/pixelmatch (ISC), restricted to counting the pixels past
  * `threshold`, and with `skipAntiAliased` not the anti-aliased ones, over
  * packed-ARGB rasters.
  */
private object Pixelmatch {

  def diffPixels(
      a: BufferedImage,
      b: BufferedImage,
      threshold: Double,
      skipAntiAliased: Boolean
  ): Int = {
    val w = a.getWidth
    val h = b.getHeight
    val img1 = a.getRGB(0, 0, w, h, null, 0, w)
    val img2 = b.getRGB(0, 0, w, h, null, 0, w)
    // The maximum YIQ distance (black vs white).
    val maxDelta = 35215.0 * threshold * threshold
    var diff = 0
    var y = 0
    while (y < h) {
      var x = 0
      while (x < w) {
        val pos = y * w + x
        if (
          math.abs(colorDelta(img1, img2, pos, pos, yOnly = false)) > maxDelta
        ) {
          val aa = skipAntiAliased && (antialiased(img1, img2, x, y, w, h) ||
            antialiased(img2, img1, x, y, w, h))
          if (!aa) diff += 1
        }
        x += 1
      }
      y += 1
    }
    diff
  }

  private inline def alpha(p: Int): Int = (p >>> 24) & 0xff
  private inline def red(p: Int): Int = (p >>> 16) & 0xff
  private inline def green(p: Int): Int = (p >>> 8) & 0xff
  private inline def blue(p: Int): Int = p & 0xff

  private def blend(c: Double, a: Double): Double = 255 + (c - 255) * a
  private def rgb2y(r: Double, g: Double, b: Double): Double =
    r * 0.29889531 + g * 0.58662247 + b * 0.11448223
  private def rgb2i(r: Double, g: Double, b: Double): Double =
    r * 0.59597799 - g * 0.27417610 - b * 0.32180189
  private def rgb2q(r: Double, g: Double, b: Double): Double =
    r * 0.21147017 - g * 0.52261711 + b * 0.31114694

  /** `yOnly` returns just the brightness delta, for the AA detector. */
  private def colorDelta(
      img1: Array[Int],
      img2: Array[Int],
      k: Int,
      m: Int,
      yOnly: Boolean
  ): Double = {
    val p1 = img1(k)
    val p2 = img2(m)
    var a1 = alpha(p1).toDouble
    var a2 = alpha(p2).toDouble
    var r1 = red(p1).toDouble
    var g1 = green(p1).toDouble
    var b1 = blue(p1).toDouble
    var r2 = red(p2).toDouble
    var g2 = green(p2).toDouble
    var b2 = blue(p2).toDouble

    if (a1 == a2 && r1 == r2 && g1 == g2 && b1 == b2) return 0.0

    if (a1 < 255) {
      a1 /= 255
      r1 = blend(r1, a1); g1 = blend(g1, a1); b1 = blend(b1, a1)
    }
    if (a2 < 255) {
      a2 /= 255
      r2 = blend(r2, a2); g2 = blend(g2, a2); b2 = blend(b2, a2)
    }

    val y1 = rgb2y(r1, g1, b1)
    val y2 = rgb2y(r2, g2, b2)
    val y = y1 - y2
    if (yOnly) return y

    val i = rgb2i(r1, g1, b1) - rgb2i(r2, g2, b2)
    val q = rgb2q(r1, g1, b1) - rgb2q(r2, g2, b2)
    val delta = 0.5053 * y * y + 0.299 * i * i + 0.1957 * q * q
    if (y1 > y2) -delta else delta
  }

  /** Mirrors pixelmatch's `antialiased`: a brighter and a darker neighbour, one
    * of them with many identical siblings in both images.
    */
  private def antialiased(
      img: Array[Int],
      img2: Array[Int],
      x1: Int,
      y1: Int,
      w: Int,
      h: Int
  ): Boolean = {
    val x0 = math.max(x1 - 1, 0)
    val y0 = math.max(y1 - 1, 0)
    val x2 = math.min(x1 + 1, w - 1)
    val y2 = math.min(y1 + 1, h - 1)
    val pos = y1 * w + x1
    var zeroes = if (x1 == x0 || x1 == x2 || y1 == y0 || y1 == y2) 1 else 0
    var min = 0.0
    var max = 0.0
    var minX = 0; var minY = 0; var maxX = 0; var maxY = 0

    var x = x0
    while (x <= x2) {
      var y = y0
      while (y <= y2) {
        if (!(x == x1 && y == y1)) {
          val delta = colorDelta(img, img, pos, y * w + x, yOnly = true)
          if (delta == 0.0) {
            zeroes += 1
            if (zeroes > 2) return false
          } else if (delta < min) {
            min = delta; minX = x; minY = y
          } else if (delta > max) {
            max = delta; maxX = x; maxY = y
          }
        }
        y += 1
      }
      x += 1
    }

    if (min == 0.0 || max == 0.0) return false

    (hasManySiblings(img, minX, minY, w, h) && hasManySiblings(
      img2,
      minX,
      minY,
      w,
      h
    )) ||
    (hasManySiblings(img, maxX, maxY, w, h) && hasManySiblings(
      img2,
      maxX,
      maxY,
      w,
      h
    ))
  }

  private def hasManySiblings(
      img: Array[Int],
      x1: Int,
      y1: Int,
      w: Int,
      h: Int
  ): Boolean = {
    val x0 = math.max(x1 - 1, 0)
    val y0 = math.max(y1 - 1, 0)
    val x2 = math.min(x1 + 1, w - 1)
    val y2 = math.min(y1 + 1, h - 1)
    val pos = y1 * w + x1
    var zeroes = if (x1 == x0 || x1 == x2 || y1 == y0 || y1 == y2) 1 else 0

    var x = x0
    while (x <= x2) {
      var y = y0
      while (y <= y2) {
        if (!(x == x1 && y == y1)) {
          if (img(pos) == img(y * w + x)) zeroes += 1
          if (zeroes > 2) return true
        }
        y += 1
      }
      x += 1
    }
    false
  }
}
