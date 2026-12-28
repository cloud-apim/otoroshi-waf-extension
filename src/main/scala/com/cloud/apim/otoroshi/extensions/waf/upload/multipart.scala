package com.cloud.apim.otoroshi.extensions.waf.upload

import com.cloud.apim.otoroshi.extensions.waf.body.MediaType
import org.apache.pekko.util.ByteString
import play.api.libs.json.{JsValue, Json}

import java.nio.channels.FileChannel
import java.nio.file.{Files, Path, StandardOpenOption}
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/**
 * What a route accepts as uploaded files (WAF-4).
 *
 * Extensions and kinds each have a deny list and an allow list: a deny list names what is never
 * accepted, an allow list, when it is not empty, everything that is. Extensions are compared without
 * their dot and in lower case; kinds are [[Magic.kinds]].
 */
final case class UploadPolicy(
    allowedExtensions: Set[String] = Set.empty,
    deniedExtensions: Set[String] = UploadPolicy.defaultDeniedExtensions.toSet,
    allowedKinds: Set[String] = Set.empty,
    deniedKinds: Set[String] = UploadPolicy.defaultDeniedKinds.toSet,
    checkMismatch: Boolean = true,
    maxFiles: Int = 100,
    maxFileSize: Long = 0L,
    archives: ArchiveLimits = ArchiveLimits(),
    scanning: Option[ScanSettings] = None
)

/**
 * How files are handed to a malware scanner (WAF-5).
 *
 * `scan` looks at a file spooled to disk. A file past `maxFileSize` is not sent, a scanner refuses
 * what is larger than it accepts; it counts as a scan that failed, as does a scanner that times out
 * or cannot be reached, and `failureRejects` decides whether that refuses the upload.
 */
final case class ScanSettings(
    scan: Path => Future[ScanVerdict],
    maxFileSize: Long,
    failureRejects: Boolean,
    // set when no scanner can be reached at all: nothing is spooled, every file fails with this
    unavailable: Option[String] = None
)

object UploadPolicy {

  /** What a web server runs or a desktop executes when it finds it on disk. */
  val defaultDeniedExtensions: Seq[String] = Seq(
    "php", "php2", "php3", "php4", "php5", "php6", "php7", "php8", "phtml", "pht", "phar", "phps", "shtml",
    "asp", "aspx", "asa", "ascx", "ashx", "asmx", "axd", "cer", "cdx", "jsp", "jspx", "jspf", "jsw", "cfm", "cfml",
    "cgi", "pl", "sh", "bash", "bat", "cmd", "com", "exe", "dll", "scr", "msi", "ps1", "vbs", "vbe", "wsf", "hta",
    "htaccess", "htpasswd"
  )

  val defaultDeniedKinds: Seq[String] = Seq("executable", "script", "html")
}

/** One file of an upload, for the report. */
final case class UploadedFile(field: Option[String], filename: String, declared: Option[String], detected: Option[Detected], size: Long) {
  def json: JsValue = Json.obj(
    "field"    -> field,
    "filename" -> filename,
    "declared" -> declared,
    "kind"     -> detected.map(_.kind),
    "format"   -> detected.map(_.format),
    "size"     -> size
  )
}

/**
 * A `multipart/form-data` body read as it streams, part by part, and every file in it judged.
 *
 * The bytes are only watched, never rewritten: whoever forwards the body forwards what came, and
 * stops when [[violation]] says so. Memory stays bounded whatever is uploaded: the bytes that could
 * still be the start of a boundary, the head of the current file (what its kind is read from) and,
 * for an archive, the entry being inflated.
 */
final class UploadScanner(boundary: String, policy: UploadPolicy) {

  private val opening    = ByteString("--" + boundary)
  private val delimiter  = ByteString("\n--" + boundary)
  private val crlf       = ByteString("\r\n")
  private val blankLine  = ByteString("\r\n\r\n")
  private val maxHeaders = 16 * 1024
  private val budget     = new ArchiveBudget()

  // the first delimiter has no line break before it, so one is assumed
  private var pending                     = crlf
  // 0: preamble, 1: after a delimiter, 2: part headers, 3: part body, 4: epilogue, 5: a part body begins
  private var state                       = 0
  private var part: Option[PartInspector] = None
  private var count                       = 0
  private val seen                        = ArrayBuffer.empty[UploadedFile]
  private val scans                       = ArrayBuffer.empty[(Option[String], String, Future[ScanVerdict])]
  @volatile private var found: Option[UploadViolation] = None

  /** The first reason to refuse the upload, once there is one. Nothing more is read after it. */
  def violation: Option[UploadViolation] = found

  def halted: Boolean = found.isDefined

  /** How many files the body carried, so far. */
  def fileCount: Int = count

  /** The files read so far, the first fifty. */
  def files: Seq[UploadedFile] = seen.toSeq

  /** Refuses the upload for a reason found outside the body's structure, its encoding for one. */
  def fail(v: UploadViolation): Unit = if (found.isEmpty) found = Some(v)

  private[upload] def scanning(field: Option[String], filename: String, verdict: Future[ScanVerdict]): Unit =
    scans += ((field, filename, verdict))

  /** Whether any file was handed to a malware scanner. */
  def scanned: Boolean = scans.nonEmpty

  /**
   * What the malware scanner said, once it has said it about every file: the first one it found
   * malware in, or a scan that could not be made when that refuses the upload.
   */
  def scanVerdict()(using ec: ExecutionContext): Future[Option[UploadViolation]] = {
    val rejectsFailures = policy.scanning.exists(_.failureRejects)
    Future.sequence(scans.toSeq.map { case (field, file, verdict) => verdict.map(v => (field, file, v)) }).map { results =>
      results
        .collectFirst { case (field, file, ScanVerdict.Infected(threat)) =>
          UploadViolation(UploadReason.Malware, s"the scanner found $threat", field, Some(file))
        }
        .orElse(results.collectFirst {
          case (field, file, ScanVerdict.Failed(reason)) if rejectsFailures =>
            UploadViolation(UploadReason.ScanFailed, s"the file could not be scanned: $reason", field, Some(file))
        })
    }
  }

  private def malformed(detail: String): Unit = fail(UploadViolation(UploadReason.Malformed, detail))

  def feed(chunk: ByteString): Unit = if (!halted) {
    if (state == 4) epilogue(chunk)
    else {
      pending = (pending ++ chunk).compact
      run()
    }
  }

  /** A server that goes on after the closing boundary would find there what nothing here judged. */
  private def epilogue(rest: ByteString): Unit =
    if (rest.exists(b => b != '\r' && b != '\n' && b != ' ' && b != '\t')) malformed("content after its closing boundary")

  /** The body is over: it must have ended with its closing boundary. */
  def finish(): Unit = {
    if (!halted && state != 4) malformed("the body ends before its closing boundary")
    close()
  }

  /** Lets go of what an archive being read holds. */
  def close(): Unit = {
    part.foreach(_.close())
    part = None
  }

  private def run(): Unit = {
    var going = true
    while (going && !halted) {
      state match {
        case 0 | 3 =>
          val i = UploadScanner.indexOf(pending, delimiter)
          if (i < 0) {
            // all but what could be the start of a delimiter, with the \r before it, is content
            val n = pending.size - delimiter.size
            if (n > 0) {
              if (state == 3) part.foreach(_.feed(pending.take(n)))
              pending = pending.drop(n)
            }
            going = false
          } else if (i == 0 || pending(i - 1) != '\r') {
            // some servers end the part here, others read on
            malformed("a boundary after a bare line feed")
          } else {
            if (state == 3) part.foreach { p =>
              p.feed(pending.take(i - 1))
              if (!halted) p.end()
              if (seen.size < 50) seen += p.file
            }
            part = None
            pending = pending.drop(i + delimiter.size)
            state = 1
          }
        case 1     =>
          if (pending.size < 2) going = false
          else if (pending(0) == '-' && pending(1) == '-') {
            state = 4
            epilogue(pending.drop(2))
            pending = ByteString.empty
            going = false
          } else {
            // transport padding may follow a boundary, then the line break ends it
            val end = UploadScanner.indexOf(pending, crlf)
            if (end < 0) {
              if (pending.size > 256) malformed("a boundary line that does not end")
              going = false
            } else if (pending.take(end).exists(b => b != ' ' && b != '\t')) {
              malformed("a boundary followed by something else than a line break")
            } else {
              pending = pending.drop(end + 2)
              state = 2
            }
          }
        case 2     =>
          if (pending.size >= 2 && pending(0) == '\r' && pending(1) == '\n') {
            start(ByteString.empty)
            pending = pending.drop(2)
            state = 5
          } else {
            val end = UploadScanner.indexOf(pending, blankLine)
            if (end < 0) {
              if (pending.size > maxHeaders) malformed(s"part headers longer than $maxHeaders bytes")
              going = false
            } else {
              start(pending.take(end))
              pending = pending.drop(end + 4)
              state = 5
            }
          }
        case 5     =>
          // a boundary without its own line break: an empty part for some, the content of this one for others
          if (pending.startsWith(opening)) malformed("a boundary right after the headers of a part")
          else if (opening.startsWith(pending)) going = false
          else state = 3
        case _     =>
          pending = ByteString.empty
          going = false
      }
    }
  }

  /** A part begins: a form field is the WAF's to read, a file is judged here. */
  private def start(headers: ByteString): Unit =
    UploadScanner.headers(headers) match {
      case Left(problem) => malformed(s"a part with $problem")
      case Right(fields) =>
        val dispositions = fields.collect { case ("content-disposition", v) => v }
        val types        = fields.collect { case ("content-type", v) => v }
        if (dispositions.size > 1 || types.size > 1) malformed("a part that gives the same header twice")
        else {
          val disposition = dispositions.headOption.getOrElse("")
          UploadScanner.fileNames(disposition) match {
            case Left(problem) => malformed(s"a part with $problem")
            case Right(names)  => names.headOption.foreach(raw => open(UploadScanner.params(disposition).get("name"), raw, names, types.headOption))
          }
        }
    }

  /** A file begins, under names that are all judged: which one the server keeps is not known here. */
  private def open(field: Option[String], raw: String, names: Seq[String], declared: Option[String]): Unit = {
    count += 1
    if (policy.maxFiles > 0 && count > policy.maxFiles)
      fail(UploadViolation(UploadReason.TooManyFiles, s"more than ${policy.maxFiles} files", field, Some(raw)))
    else
      names
        .flatMap(n => FileName.readings(n).map(r => (n, FileName.check(FileName.of(r), policy.deniedExtensions, policy.allowedExtensions))))
        .collectFirst { case (n, Some((reason, detail))) => UploadViolation(reason, detail, field, Some(n)) } match {
        case Some(v) => fail(v)
        case None    => part = Some(new PartInspector(field, raw, FileName.of(raw), declared, this, policy, budget))
      }
  }
}

object UploadScanner {

  /**
   * The boundary of a `multipart/form-data` body: `None` when the body is not one, a `Left` when it
   * says it is one and gives no usable boundary.
   */
  def boundaryOf(contentType: Option[String]): Option[Either[String, String]] =
    contentType.filter(ct => MediaType.of(ct) == "multipart/form-data").map { ct =>
      parameters(ct).collect { case ("boundary", b) => b.trim }.distinct match {
        case Seq(b) if b.nonEmpty && b.length <= 200 => Right(b)
        case several if several.size > 1             => Left("two boundaries")
        case _                                       => Left("no boundary")
      }
    }

  /** Where `needle` first starts in `hay`, or -1. */
  def indexOf(hay: ByteString, needle: ByteString): Int = {
    val first = needle(0)
    var i     = hay.indexOf(first)
    while (i >= 0 && i + needle.size <= hay.size) {
      var k = 1
      while (k < needle.size && hay(i + k) == needle(k)) k += 1
      if (k == needle.size) return i
      i = hay.indexOf(first, i + 1)
    }
    -1
  }

  /**
   * A part's headers, in order, with lower-cased names. Browsers send UTF-8 file names as they are.
   *
   * A line that begins with a space goes on with the header before it. What servers would cut in
   * different places is a `Left`: a line break of another kind, or one in the middle of a value.
   */
  def headers(block: ByteString): Either[String, Seq[(String, String)]] = {
    val lines = block.utf8String.split("\r\n").toSeq
    if (lines.exists(l => l.contains('\r') || l.contains('\n'))) Left("a bare line break in its headers")
    else if (lines.headOption.exists(folded)) Left("headers that begin with a space")
    else {
      val unfolded = lines.foldLeft(Vector.empty[String]) { (acc, l) => if (folded(l)) acc.init :+ s"${acc.last}\r${l.trim}" else acc :+ l }
      if (unfolded.exists(cutsValue)) Left("a value on two lines")
      else
        Right(unfolded.map(_.replace('\r', ' ')).flatMap { line =>
          val i = line.indexOf(':')
          Option.when(i > 0)(line.substring(0, i).trim.toLowerCase -> line.substring(i + 1).trim)
        })
    }
  }

  private def folded(line: String): Boolean = line.startsWith(" ") || line.startsWith("\t")

  /** Whether one of the places a header was folded at, marked by a `\r`, is between quotes. */
  private def cutsValue(line: String): Boolean = {
    var quoted = false
    line.exists { c =>
      if (c == '"') quoted = !quoted
      c == '\r' && quoted
    }
  }

  private val nameParameter = """(?i)filename\s*\*?[0-9]*\*?\s*=""".r

  /**
   * The names a `Content-Disposition` gives its file: none when it is a form field, the RFC 8187 one
   * first when there are two.
   *
   * Two are common, `filename` being the plain version of `filename*` for who does not read it, and
   * then both end the same way. A part whose names could be read as two different files is a `Left`.
   */
  def fileNames(disposition: String): Either[String, Seq[String]] = {
    val all      = parameters(disposition).filter(_._1.startsWith("filename"))
    val plain    = all.collect { case ("filename", v) => v }
    val extended = all.collect { case ("filename*", v) => UploadScanner.extended(v).getOrElse(v) }
    val names    = (extended ++ plain).filter(_.nonEmpty)
    if (plain.size > 1 || extended.size > 1) Left("the same file name parameter twice")
    else if (nameParameter.findAllIn(disposition).size != plain.size + extended.size) Left("a file name given in pieces, or inside another value")
    else if (names.map(n => FileName.of(n).last).distinct.size > 1) Left(s"two names for its file, '${names.head}' and '${names.last}'")
    else Right(names)
  }

  /** The parameters of a header value, `form-data; name="f"; filename="a.png"`, by lower-cased name. */
  def params(value: String): Map[String, String] = parameters(value).toMap

  /** The same, in order, with the ones given twice. */
  def parameters(value: String): Seq[(String, String)] = {
    val segments = ArrayBuffer.empty[String]
    val current  = new StringBuilder
    var quoted   = false
    var i        = 0
    while (i < value.length) {
      val c = value.charAt(i)
      if (c == '"') quoted = !quoted
      if (c == '\\' && quoted && i + 1 < value.length && value.charAt(i + 1) == '"') {
        current.append("\\\"")
        i += 1
      } else if (c == ';' && !quoted) {
        segments += current.toString
        current.clear()
      } else current.append(c)
      i += 1
    }
    segments += current.toString
    segments.toSeq.drop(1).flatMap { segment =>
      val eq = segment.indexOf('=')
      Option.when(eq > 0) {
        val v = segment.substring(eq + 1).trim
        segment.substring(0, eq).trim.toLowerCase -> (
          if (v.length >= 2 && v.startsWith("\"") && v.endsWith("\"")) v.substring(1, v.length - 1).replace("\\\"", "\"") else v
        )
      }
    }
  }

  /** An RFC 8187 value, `UTF-8''na%C3%AFve.png` or `UTF-8'fr'na%C3%AFve.png`, decoded. */
  def extended(value: String): Option[String] =
    value.split("'", 3) match {
      case Array(charset, _, name) => Try(java.net.URLDecoder.decode(name.replace("+", "%2B"), charset.trim)).toOption
      case _                       => None
    }
}

/** One uploaded file, read as it streams: its kind from its first bytes, its size, its archive contents. */
private[upload] final class PartInspector(
    field: Option[String],
    raw: String,
    name: FileName,
    declared: Option[String],
    scanner: UploadScanner,
    policy: UploadPolicy,
    budget: ArchiveBudget
) {

  // enough to recognise any format here, and to find code hidden after an image header
  private val sniffSize                         = 64 * 1024
  private var size                              = 0L
  private var head                              = ByteString.empty
  private var classified                        = false
  private var detected: Option[Detected]        = None
  private var archive: Option[ArchiveReader]    = None
  // the end of what was read of a file that should carry no code, for a marker cut between two chunks
  private var watched: Option[String]           = None
  private val overlap                           = 64

  private def fail(reason: UploadReason, detail: String): Unit = scanner.fail(UploadViolation(reason, detail, field, Some(raw)))

  // WAF-5: the file as it arrives, for the malware scanner to read once it has all of it
  private var spool: Option[(Path, FileChannel)] = None
  private var unspooled                          = false

  def file: UploadedFile = UploadedFile(field, raw, declared, detected, size)

  private def toSpool(bytes: ByteString): Unit = policy.scanning.filter(_.unavailable.isEmpty).foreach { settings =>
    if (!unspooled) {
      if (size > settings.maxFileSize) {
        // past what the scanner accepts, nothing is sent and nothing more is kept
        unspooled = true
        dropSpool()
      } else {
        val (_, channel) = spool.getOrElse {
          val path = Files.createTempFile("cloud-apim-upload-", ".scan")
          val ch   = FileChannel.open(path, StandardOpenOption.WRITE)
          spool = Some((path, ch))
          (path, ch)
        }
        val buffer = bytes.asByteBuffer
        while (buffer.hasRemaining) channel.write(buffer)
      }
    }
  }

  private def dropSpool(): Unit = {
    spool.foreach { case (path, channel) =>
      Try(channel.close())
      Try(Files.deleteIfExists(path))
    }
    spool = None
  }

  /** Hands the spooled file to the scanner, which deletes it once it has answered. */
  private def scan(): Unit = policy.scanning.foreach { settings =>
    if (settings.unavailable.isDefined) scanner.scanning(field, raw, Future.successful(ScanVerdict.Failed(settings.unavailable.get)))
    else if (unspooled) scanner.scanning(field, raw, Future.successful(ScanVerdict.Failed(s"larger than ${settings.maxFileSize} bytes, not scanned")))
    else
      spool.foreach { case (path, channel) =>
        Try(channel.close())
        spool = None
        // a scanner that cannot be reached is a failed scan, never a failed upload of its own
        val verdict = Try(settings.scan(path))
          .fold(e => Future.successful(ScanVerdict.failure(e)), identity)
          .recover { case e => ScanVerdict.failure(e) }(using ExecutionContext.parasitic)
        verdict.onComplete(_ => Try(Files.deleteIfExists(path)))(using ExecutionContext.parasitic)
        scanner.scanning(field, raw, verdict)
      }
  }

  def feed(bytes: ByteString): Unit = if (!scanner.halted && bytes.nonEmpty) {
    size += bytes.size
    toSpool(bytes)
    if (policy.maxFileSize > 0L && size > policy.maxFileSize) fail(UploadReason.FileTooLarge, s"larger than ${policy.maxFileSize} bytes")
    else if (classified) follow(bytes)
    else {
      // the head is the same however the file is cut
      val (first, rest) = bytes.splitAt(sniffSize - head.size)
      head = head ++ first
      if (head.size >= sniffSize) classify()
      if (rest.nonEmpty && !scanner.halted) follow(rest)
    }
  }

  private def follow(bytes: ByteString): Unit = {
    archive.foreach(_.feed(bytes))
    watch(bytes)
  }

  def end(): Unit = {
    if (!scanner.halted && !classified) classify()
    if (!scanner.halted) {
      archive.foreach(_.finish())
      scan()
    } else close()
  }

  def close(): Unit = {
    archive.foreach(_.close())
    dropSpool()
  }

  private def classify(): Unit = {
    classified = true
    val d         = Magic.sniff(head)
    detected = Some(d)
    val mediaType = declared.map(MediaType.of)
    if (policy.deniedKinds.contains(d.kind)) fail(UploadReason.DeniedType, s"${d.format} content, a kind that is refused (${d.kind})")
    else if (policy.allowedKinds.nonEmpty && !policy.allowedKinds.contains(d.kind))
      fail(UploadReason.TypeNotAllowed, s"${d.format} content, a kind that is not accepted (${d.kind})")
    else if (Magic.polyglot(d, head)) fail(UploadReason.Polyglot, s"${d.format} content that also carries code")
    else if (policy.checkMismatch) Magic.mismatch(d, name.last, mediaType).foreach(m => fail(UploadReason.TypeMismatch, m))
    if (!scanner.halted && Set("image", "document", "media").contains(d.kind)) watched = Some(Magic.lowered(head.takeRight(overlap)))
    if (!scanner.halted && d.kind == "archive") {
      val ctx    = new ArchiveContext(policy.archives, budget, policy.deniedExtensions, scanner.fail, () => scanner.halted, field, Some(raw))
      val reader = new ArchiveReader(d.format, ctx)
      archive = Some(reader)
      reader.feed(head)
    }
    head = ByteString.empty
  }

  /** Code is looked for up to the end: an interpreter does not mind how far it is. */
  private def watch(bytes: ByteString): Unit = for (before <- watched; d <- detected) {
    val text = before + Magic.lowered(bytes)
    watched = Some(text.takeRight(overlap))
    if (Magic.carriesCode(d, text)) {
      watched = None
      if (d.format != "svg") fail(UploadReason.Polyglot, s"${d.format} content that also carries code")
      else if (policy.deniedKinds.contains("html")) fail(UploadReason.DeniedType, "svg-with-script content, a kind that is refused (html)")
    }
  }
}
