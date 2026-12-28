package com.cloud.apim.otoroshi.extensions.waf.reputation

import org.apache.pekko.stream.{Materializer, StreamLimitReachedException}
import org.apache.pekko.stream.scaladsl.{FileIO, Sink}
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import play.api.libs.json.{JsString, JsValue}
import play.api.libs.ws.{writeableOf_JsValue, writeableOf_String}

import java.net.URI
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/** `maxBytes` fails the call once more than that arrived, rather than holding all of it. */
final case class HttpCall(
    method: String,
    url: String,
    headers: Seq[(String, String)] = Seq.empty,
    body: Option[JsValue] = None,
    timeout: FiniteDuration,
    followRedirects: Boolean = true,
    maxBytes: Option[Long] = None
)

/**
 * The bytes are kept raw and decoded lazily.
 *
 * Most feeds are text, but an ASN table ships as a gzipped file — decoding that to a String on the
 * way in would corrupt it before anyone got the chance to decompress it.
 */
final case class HttpResult(status: Int, bodyBytes: Array[Byte], headers: Map[String, Seq[String]]) {
  lazy val body: String = new String(bodyBytes, java.nio.charset.StandardCharsets.UTF_8)
  def header(name: String): Option[String] =
    headers.collectFirst { case (key, values) if key.equalsIgnoreCase(name) => values }.flatMap(_.headOption)
  def isSuccess: Boolean = status >= 200 && status < 300
}

/** A body written to a file rather than held: only a successful response writes anything. */
final case class HttpDownload(status: Int, bytes: Long, headers: Map[String, Seq[String]]) {
  def header(name: String): Option[String] =
    headers.collectFirst { case (key, values) if key.equalsIgnoreCase(name) => values }.flatMap(_.headOption)
  def isSuccess: Boolean  = status >= 200 && status < 300
  def isRedirect: Boolean = HttpRedirects.isRedirect(status)
}

/**
 * Redirects, followed here rather than by the client: it sends the headers of the first request to
 * wherever it is told to go, and those configured for a list or a database are for its server only.
 */
object HttpRedirects {

  val maxHops: Int = 5

  // what says nothing about who is asking
  private val neutral = Set("accept", "if-modified-since", "if-none-match", "user-agent")

  def isRedirect(status: Int): Boolean = status == 301 || status == 302 || status == 303 || status == 307 || status == 308

  private def port(uri: URI): Int =
    if (uri.getPort != -1) uri.getPort else if (uri.getScheme.equalsIgnoreCase("https")) 443 else 80

  /** Whether what is meant for the server of `from` can be sent to the one of `to`: the same one, or its https side. */
  def sameServer(from: String, to: String): Boolean = Try {
    val (a, b) = (URI.create(from), URI.create(to))
    val same   = a.getScheme.equalsIgnoreCase(b.getScheme) && port(a) == port(b)
    val secure = a.getScheme.equalsIgnoreCase("http") && b.getScheme.equalsIgnoreCase("https") && port(a) == 80 && port(b) == 443
    a.getHost.equalsIgnoreCase(b.getHost) && (same || secure)
  }.getOrElse(false)

  /** Where an answer leads. Throws on what is not an address to go to. */
  def target(from: String, location: String): String = {
    val next = URI.create(from).resolve(location.trim)
    if (!Option(next.getScheme).exists(s => s.equalsIgnoreCase("http") || s.equalsIgnoreCase("https")))
      throw new IllegalStateException("redirected to something that is not an http url")
    next.toString
  }

  /** Sends `request`, then what its redirects ask for. One that carries a body is never sent again. */
  def follow[A](request: HttpCall, hops: Int = maxHops)(send: HttpCall => Future[A])(answer: A => (Int, Option[String]))(using
      ec: ExecutionContext
  ): Future[A] =
    send(request.copy(followRedirects = false)).flatMap { response =>
      val (status, location) = answer(response)
      if (!request.followRedirects || request.body.isDefined || !isRedirect(status) || location.isEmpty) Future.successful(response)
      else if (hops <= 0) Future.failed(new IllegalStateException("too many redirects"))
      else {
        val next    = target(request.url, location.get)
        val headers = if (sameServer(request.url, next)) request.headers else request.headers.filter(h => neutral.contains(h._1.toLowerCase))
        val method  = if (status == 307 || status == 308 || request.method.equalsIgnoreCase("HEAD")) request.method else "GET"
        follow(request.copy(method = method, url = next, headers = headers), hops - 1)(send)(answer)
      }
    }
}

/**
 * The whole outbound surface of this module, in one place.
 *
 * Narrow on purpose: the feed refresher and the CrowdSec client need four verbs and a timeout, not
 * an Otoroshi `Env`. Depending on this rather than on `Env` is what lets the CrowdSec integration
 * suite drive the real client against a real Local API without booting a gateway.
 */
trait ReputationHttpClient {
  def call(request: HttpCall): Future[HttpResult]

  /**
   * Streams a body to `target`, failing once more than `maxBytes` arrived.
   *
   * A geolocation database is up to a few hundred megabytes, which must never sit in the heap. This
   * default buffers the body, which is what a test double wants; the production client streams.
   */
  def download(request: HttpCall, target: java.nio.file.Path, maxBytes: Long): Future[HttpDownload] =
    call(request).map { res =>
      if (res.isSuccess) {
        if (res.bodyBytes.length.toLong > maxBytes) throw new IllegalStateException(s"body larger than $maxBytes bytes")
        java.nio.file.Files.write(target, res.bodyBytes)
      }
      HttpDownload(res.status, if (res.isSuccess) res.bodyBytes.length.toLong else 0L, res.headers)
    }(using ExecutionContext.parasitic)
}

/** Production implementation, over Otoroshi's pooled and configured WS client. */
class EnvHttpClient(env: Env) extends ReputationHttpClient {

  private given ExecutionContext = env.otoroshiExecutionContext
  private given Materializer     = env.otoroshiMaterializer

  override def download(request: HttpCall, target: java.nio.file.Path, maxBytes: Long): Future[HttpDownload] =
    HttpRedirects.follow(request)(downloadOnce(_, target, maxBytes))(res => (res.status, res.header("Location")))

  private def downloadOnce(request: HttpCall, target: java.nio.file.Path, maxBytes: Long): Future[HttpDownload] = {
    env.Ws
      .url(request.url)
      .withRequestTimeout(request.timeout)
      .withFollowRedirects(false)
      .withHttpHeaders(request.headers*)
      .withMethod(request.method.toUpperCase)
      .stream()
      .flatMap { response =>
        val headers = response.headers.view.mapValues(_.toSeq).toMap
        if (response.status >= 200 && response.status < 300) {
          response.bodyAsSource
            .limitWeighted(maxBytes)(_.size.toLong)
            .runWith(FileIO.toPath(target))
            .map(io => HttpDownload(response.status, io.count, headers))
        } else {
          response.bodyAsSource.runWith(Sink.ignore).map(_ => HttpDownload(response.status, 0L, headers))
        }
      }
  }

  override def call(request: HttpCall): Future[HttpResult] =
    HttpRedirects.follow(request)(callOnce)(res => (res.status, res.header("Location")))

  // delegated: the client throws on a url it cannot read, and that is a failed call like any other
  private def callOnce(request: HttpCall): Future[HttpResult] = Future.delegate {
    val base = env.Ws
      .url(request.url)
      .withRequestTimeout(request.timeout)
      .withFollowRedirects(false)
      .withHttpHeaders(request.headers*)
    val prepared = request.body match {
      // a body that is not json, a form for one, comes as a string: sent as json it would be between quotes
      case Some(text: JsString) => base.withBody(text.value)
      case Some(json)           => base.withBody(json)
      case None                 => base
    }
    request.maxBytes match {
      case None      =>
        prepared.execute(request.method.toUpperCase).map { response =>
          HttpResult(response.status, response.bodyAsBytes.toArray, response.headers.view.mapValues(_.toSeq).toMap)
        }
      case Some(max) =>
        prepared.withMethod(request.method.toUpperCase).stream().flatMap { response =>
          response.bodyAsSource
            .limitWeighted(max)(_.size.toLong)
            .runFold(ByteString.empty)(_ ++ _)
            .recoverWith { case _: StreamLimitReachedException => Future.failed(new IllegalStateException(s"it answered with more than $max bytes")) }
            .map(body => HttpResult(response.status, body.toArray, response.headers.view.mapValues(_.toSeq).toMap))
        }
    }
  }
}
