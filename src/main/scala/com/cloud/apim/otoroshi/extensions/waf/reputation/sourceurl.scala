package com.cloud.apim.otoroshi.extensions.waf.reputation

import java.net.URI
import scala.util.Try
import scala.util.matching.Regex

/**
 * The url of a list, as it may be shown: many providers take their key or their token in it.
 *
 * What runs holds that url with the references to a vault filled in, and whoever sees the page of a
 * feed is not always allowed to read what the vault keeps. So a status shows the url as the entity
 * holds it, and an error, which repeats the one that was called, loses it.
 */
object SourceUrl {

  private val User = "^([a-zA-Z][a-zA-Z0-9+.-]*://)[^/?#]*@".r
  private val Any  = """(?i)\bhttps?://[^\s"'<>]+""".r

  /** Without its credentials, and without its query string, where the providers put the token. */
  def redact(url: String): String = {
    val anonymous = User.replaceFirstIn(url, "$1")
    val cut       = anonymous.indexWhere(c => c == '?' || c == '#')
    if (cut < 0) anonymous else s"${anonymous.substring(0, cut + 1)}…"
  }

  def hasReference(url: String): Boolean = url.contains("${vault://")

  /** The url of an entity as it is stored; one that is not known any more only says where it goes. */
  def shown(stored: Option[String], called: String): String = stored.map(redact).getOrElse(origin(called))

  def origin(url: String): String =
    Try(URI.create(redact(url).takeWhile(_ != '?'))).toOption.filter(_.getHost != null) match {
      case Some(uri) => s"${uri.getScheme}://${uri.getHost}${if (uri.getPort < 0) "" else s":${uri.getPort}"}/…"
      case None      => "…"
    }

  /** An error about these urls, which exceptions and servers like to repeat, whole or in part. */
  def scrub(text: String, called: String*): String = {
    val urls  = called.map(_.trim).filter(_.nonEmpty)
    val whole = urls.foldLeft(text)((t, url) => t.replace(url, origin(url)))
    // what a server answers about a path it does not know, and the values of the query string by themselves
    val parts = urls.flatMap { url =>
      val rest  = url.replaceFirst("^[a-zA-Z][a-zA-Z0-9+.-]*://[^/?#]*", "")
      val query = rest.dropWhile(_ != '?').drop(1).takeWhile(_ != '#')
      Seq(rest, rest.takeWhile(_ != '?')).filter(_.length > 1) ++ query.split('&').map(_.dropWhile(_ != '=').drop(1)).filter(_.length > 3)
    }.distinct.sortBy(-_.length)
    val hidden = parts.foldLeft(whole)((t, part) => t.replace(part, "…"))
    Any.replaceAllIn(hidden, m => Regex.quoteReplacement(redact(m.matched)))
  }
}
