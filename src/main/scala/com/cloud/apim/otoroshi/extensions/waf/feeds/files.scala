package com.cloud.apim.otoroshi.extensions.waf.feeds

import play.api.{Configuration, Logger}

import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.util.{Try, Using}

/**
 * The bundles copied onto the machine, for the feeds whose url is a `file:`.
 *
 * A feed is written by who administers a tenant, and the machine is someone else's: only the files of
 * the directory its configuration names are read, and one answer is given for all that cannot be, so
 * that a feed says nothing of what else is on the disk. The reason goes to the logs.
 */
final class BundleFiles(directory: Option[Path], maxBytes: Long, logger: Logger) {

  def read(url: String): Either[String, String] = directory match {
    case None      => Left(s"a file: feed needs the directory of its bundles in the configuration, ${BundleFiles.DirectoryKey}")
    case Some(dir) =>
      open(dir, url).toEither.left.map { err =>
        logger.warn(s"the bundle of a file: feed could not be read from '$dir': $err")
        s"no bundle to read there: it has to be a file of the directory ${BundleFiles.DirectoryKey} names, of at most $maxBytes bytes"
      }
  }

  private def open(dir: Path, url: String): Try[String] = Try {
    // the real path is the one compared, and the one opened: a link may lead anywhere
    val root = dir.toRealPath()
    val file = Paths.get(new URI(url)).toRealPath()
    if (!file.startsWith(root)) throw new IllegalArgumentException(s"'$file' is not in it")
    if (!Files.isRegularFile(file)) throw new IllegalArgumentException(s"'$file' is not a file")
    val bytes = Using.resource(Files.newInputStream(file))(_.readNBytes((maxBytes + 1L).min(Int.MaxValue.toLong - 8L).toInt))
    if (bytes.length.toLong > maxBytes) throw new IllegalArgumentException(s"'$file' is over $maxBytes bytes")
    new String(bytes, StandardCharsets.UTF_8)
  }
}

object BundleFiles {

  val DirectoryKey: String = "rule-feeds.file-dir"

  /** What a bundle can weigh, wherever it comes from. */
  def maxBytes(configuration: Configuration): Long =
    configuration.getOptional[Long]("rule-feeds.max-size-mb").getOrElse(20L).max(1L).min(1024L) * 1024L * 1024L

  def from(configuration: Configuration, logger: Logger): BundleFiles = new BundleFiles(
    configuration.getOptional[String](DirectoryKey).map(_.trim).filter(_.nonEmpty).map(dir => Paths.get(dir)),
    maxBytes(configuration),
    logger
  )
}
