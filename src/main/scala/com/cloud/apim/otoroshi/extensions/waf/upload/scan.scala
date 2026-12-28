package com.cloud.apim.otoroshi.extensions.waf.upload

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{FileIO, Sink, Source, Tcp}
import org.apache.pekko.util.ByteString

import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ExecutionContext, Future}

/** What a malware scanner said about one file (WAF-5). */
sealed trait ScanVerdict

object ScanVerdict {
  case object Clean                              extends ScanVerdict
  final case class Infected(threat: String)      extends ScanVerdict
  final case class Failed(reason: String)        extends ScanVerdict

  /** A scan that threw, said in words an operator reads: the cause, not the stream stage it surfaced in. */
  def failure(e: Throwable): Failed = {
    val root = Iterator.iterate(e)(_.getCause).takeWhile(_ != null).toSeq.last
    root match {
      case _: java.util.concurrent.TimeoutException => Failed("the scanner did not answer in time")
      case _: java.net.ConnectException             => Failed("the scanner could not be reached")
      case other                                    => Failed(Option(other.getMessage).getOrElse(other.getClass.getSimpleName))
    }
  }
}

/** Something that can look at a file and say whether it carries malware. */
trait MalwareScanning {
  def scan(file: Path)(using mat: Materializer, ec: ExecutionContext): Future[ScanVerdict]
}

/**
 * The two protocols every antivirus product speaks to a gateway.
 *
 * Both are sent over a plain TCP connection, the file streamed from disk, and the answer read as far
 * as its verdict: neither waits for the server to close the connection, which ICAP servers in
 * particular keep open.
 */
object MalwareScanners {

  /**
   * clamd's `INSTREAM`: the file in chunks, each prefixed by its length on four bytes, a zero-length
   * chunk to end it, and one line back, `stream: OK` or `stream: <threat> FOUND`.
   *
   * clamd refuses a stream past its `StreamMaxLength` (25 MB by default), which is why a scanner's
   * `max_file_size` must stay under it.
   */
  final class Clamd(host: String, port: Int, timeout: FiniteDuration)(using system: ActorSystem) extends MalwareScanning {

    private def framed(chunk: ByteString): ByteString =
      ByteString.newBuilder.putInt(chunk.size)(using ByteOrder.BIG_ENDIAN).result() ++ chunk

    override def scan(file: Path)(using mat: Materializer, ec: ExecutionContext): Future[ScanVerdict] = {
      val request = Source
        .single(ByteString("zINSTREAM\u0000"))
        .concat(FileIO.fromPath(file, 64 * 1024).map(framed))
        .concat(Source.single(ByteString(0, 0, 0, 0)))
      MalwareScanners.exchange(request, host, port, timeout, _.contains(0.toByte)).map { raw =>
        val answer = raw.takeWhile(_ != 0).utf8String.trim
        if (answer.endsWith(": OK")) ScanVerdict.Clean
        else if (answer.endsWith(" FOUND")) ScanVerdict.Infected(answer.stripPrefix("stream:").stripSuffix(" FOUND").trim)
        else ScanVerdict.Failed(if (answer.isEmpty) "clamd answered nothing" else s"clamd answered: $answer")
      }
    }
  }

  /**
   * ICAP (RFC 3507): the file wrapped in an HTTP message, `RESPMOD` or `REQMOD`, and sent chunked.
   * `204 No Content` means the scanner has nothing to change, so nothing to object to. A server may
   * also answer `200` and send the same content back, or replace it for something it found: the content
   * tells the two apart when no header names a threat.
   */
  final class Icap(host: String, port: Int, service: String, mode: String, timeout: FiniteDuration)(using system: ActorSystem)
      extends MalwareScanning {

    private val respmod = !mode.trim.equalsIgnoreCase("reqmod")

    private val encapsulatedHttp: String =
      if (respmod) "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n\r\n"
      else s"POST /upload HTTP/1.1\r\nHost: $host\r\nContent-Type: application/octet-stream\r\n\r\n"

    private def head: ByteString = {
      val method = if (respmod) "RESPMOD" else "REQMOD"
      val parts  = if (respmod) "res-hdr=0, res-body" else "req-hdr=0, req-body"
      ByteString(
        s"$method icap://$host:$port/${service.stripPrefix("/")} ICAP/1.0\r\n" +
          s"Host: $host\r\n" +
          "Allow: 204\r\n" +
          "Connection: close\r\n" +
          s"Encapsulated: $parts=${encapsulatedHttp.getBytes(StandardCharsets.UTF_8).length}\r\n\r\n" +
          encapsulatedHttp
      )
    }

    private def chunk(bytes: ByteString): ByteString = ByteString(s"${bytes.size.toHexString}\r\n") ++ bytes ++ ByteString("\r\n")

    override def scan(file: Path)(using mat: Materializer, ec: ExecutionContext): Future[ScanVerdict] = {
      val sent    = MessageDigest.getInstance("SHA-256")
      val answer  = new IcapAnswer()
      val request = Source
        .single(head)
        .concat(FileIO.fromPath(file, 64 * 1024).filter(_.nonEmpty).map { bytes =>
          sent.update(bytes.toArray)
          chunk(bytes)
        })
        .concat(Source.single(ByteString("0\r\n\r\n")))
      request
        .via(Tcp(system).outgoingConnection(host, port))
        .takeWhile(bytes => !answer.feed(bytes), inclusive = true)
        .completionTimeout(timeout)
        .runWith(Sink.ignore)
        .map(_ => icapVerdict(answer.head, unchanged = answer.content.exists(MessageDigest.isEqual(_, sent.digest()))))
    }
  }

  /**
   * An ICAP answer as it arrives: its head, then the digest of the content that comes back with it.
   *
   * A server can send a whole file back, so the content is read as it goes by and not kept. It is only
   * read when nothing in the head settles the verdict.
   */
  private[upload] final class IcapAnswer {

    private val crlf      = ByteString("\r\n")
    private val digest    = MessageDigest.getInstance("SHA-256")
    private var pending   = ByteString.empty
    private var remaining = 0L
    // what `pending` starts with: the head, the encapsulated http head to skip, a chunk size, a chunk
    private var step      = "head"

    var head: String                 = ""
    /** The digest of the content sent back, once it is whole. */
    var content: Option[Array[Byte]] = None

    /** Reads what arrived, and says whether the answer needs nothing more. */
    def feed(bytes: ByteString): Boolean = {
      pending = pending ++ bytes
      var more = true
      while (more && step != "done") more = advance()
      step == "done"
    }

    // false when it takes more bytes to go on
    private def advance(): Boolean = step match {
      case "head" =>
        val end = UploadScanner.indexOf(pending, crlf ++ crlf)
        if (end < 0) {
          // not a head: what is there is judged as it is
          if (pending.size >= 64 * 1024) { head = pending.utf8String; step = "done" }
          false
        } else {
          head = pending.take(end).utf8String
          pending = pending.drop(end + 4)
          val (status, headers) = icapHead(head)
          val body              = headers.get("encapsulated").flatMap(BodyAt.findFirstMatchIn).flatMap(_.group(1).toLongOption)
          step = if (status == 200 && !ThreatHeaders.exists(headers.contains) && body.isDefined) "skip" else "done"
          remaining = body.getOrElse(0L)
          true
        }
      case "skip" =>
        val skipped = pending.size.toLong.min(remaining).toInt
        pending = pending.drop(skipped)
        remaining -= skipped
        if (remaining == 0L) step = "size"
        remaining == 0L
      case "size" =>
        val end = UploadScanner.indexOf(pending, crlf)
        if (end < 0) {
          if (pending.size >= 1024) step = "done"
          false
        } else {
          // `<hex size>;<extensions>`. a line that is not one leaves the content unread, so not the same
          val size = scala.util.Try(java.lang.Long.parseLong(pending.take(end).utf8String.takeWhile(_ != ';').trim, 16)).getOrElse(-1L)
          pending = pending.drop(end + 2)
          remaining = size
          if (size == 0L) content = Some(digest.digest())
          step = if (size > 0L) "chunk" else "done"
          true
        }
      case _      =>
        // the chunk, then the line end that closes it
        val taken = pending.size.toLong.min(remaining).toInt
        digest.update(pending.take(taken).toArray)
        pending = pending.drop(taken)
        remaining -= taken
        if (remaining == 0L && pending.size >= 2) {
          pending = pending.drop(2)
          step = "size"
          true
        } else false
    }
  }

  private val BodyAt        = "(?:req|res|opt)-body=(\\d+)".r
  private val ThreatHeaders = Seq("x-infection-found", "x-virus-id", "x-violations-found")

  private def icapHead(answer: String): (Int, Map[String, String]) = {
    val lines   = answer.split("\r\n").toSeq
    val status  = lines.headOption.flatMap(_.split(' ').lift(1)).flatMap(_.toIntOption).getOrElse(0)
    val headers = lines.drop(1).takeWhile(_.nonEmpty).flatMap { l =>
      val i = l.indexOf(':')
      Option.when(i > 0)(l.substring(0, i).trim.toLowerCase -> l.substring(i + 1).trim)
    }.toMap
    (status, headers)
  }

  /**
   * What an ICAP answer says, from its status line and the headers antivirus servers set. `unchanged`
   * is whether it sent back what it was given.
   */
  def icapVerdict(answer: String, unchanged: Boolean = false): ScanVerdict = {
    val (status, headers) = icapHead(answer)
    // `X-Infection-Found: Type=0; Resolution=2; Threat=Eicar-Test-Signature;` is the common form
    def threat: String = headers
      .get("x-infection-found")
      .flatMap(_.split(';').map(_.trim).find(_.toLowerCase.startsWith("threat=")).map(_.drop(7)))
      .orElse(headers.get("x-virus-id"))
      .orElse(headers.get("x-violations-found"))
      .getOrElse("a threat the scanner did not name")
    status match {
      case 204                                                          => ScanVerdict.Clean
      case 200 if unchanged && !ThreatHeaders.exists(headers.contains) => ScanVerdict.Clean
      case 200                                                          => ScanVerdict.Infected(threat)
      case 0                                                            => ScanVerdict.Failed("the ICAP server answered nothing readable")
      case other                                                        => ScanVerdict.Failed(s"the ICAP server answered $other")
    }
  }

  /** Sends `request`, reads until `complete` says the answer is whole, within `timeout`. */
  private def exchange(request: Source[ByteString, ?], host: String, port: Int, timeout: FiniteDuration, complete: ByteString => Boolean)(using
      system: ActorSystem,
      mat: Materializer,
      ec: ExecutionContext
  ): Future[ByteString] =
    request
      .via(Tcp(system).outgoingConnection(host, port))
      .scan(ByteString.empty)(_ ++ _)
      .takeWhile(acc => !complete(acc) && acc.size < 64 * 1024, inclusive = true)
      .completionTimeout(timeout)
      .runWith(Sink.lastOption)
      .map(_.getOrElse(ByteString.empty))

  /**
   * The EICAR test file, which every antivirus reports and which harms nothing.
   *
   * Assembled at run time from its base64 form, so no source file and no class file of this
   * extension carries the string an antivirus on a developer's machine would quarantine.
   */
  def eicar: ByteString =
    ByteString(Base64.getDecoder.decode("WDVPIVAlQEFQWzRcUFpYNTQoUF4pN0NDKTd9JEVJQ0FSLVNUQU5EQVJELUFOVElWSVJVUy1URVNULUZJTEUhJEgrSCo="))
}
