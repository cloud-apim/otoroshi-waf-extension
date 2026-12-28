package com.cloud.apim.otoroshi.extensions.waf.upload

import com.cloud.apim.otoroshi.extensions.waf.body.{DecompressionLimits, StreamDecoder}
import org.apache.pekko.util.ByteString

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.{DataFormatException, Inflater}
import scala.collection.mutable

/**
 * What an uploaded archive may expand to, and how deep it may nest.
 *
 * `maxDepth` counts archives: 1 is an archive with no archive inside, 3 lets a zip carry a war
 * carrying jars. The ratio is only judged past [[DecompressionLimits.ratioFloor]], as for request
 * bodies. `unreadable` decides what happens to what cannot be looked into (an encrypted entry, a
 * compression method nothing here decodes, a 7z or a rar): `reject` or `allow`.
 */
final case class ArchiveLimits(
    maxDepth: Int = 3,
    maxEntries: Int = 10000,
    maxExpandedSize: Long = 256L * 1024L * 1024L,
    maxRatio: Long = 100L,
    unreadable: String = "reject",
    checkEntryExtensions: Boolean = false
) {
  def rejectsUnreadable: Boolean = !unreadable.trim.equalsIgnoreCase("allow")
}

/**
 * What the archives of one upload have cost so far.
 *
 * The budget is the whole request's, not one archive's: two hundred archives each just under the
 * limit are as much of a bomb as one archive over it.
 */
final class ArchiveBudget {
  var compressed: Long = 0L
  var expanded: Long   = 0L
  var entries: Int     = 0
}

/** What one uploaded archive is read with: the shared budget, the policy, and where a violation goes. */
final class ArchiveContext(
    val limits: ArchiveLimits,
    budget: ArchiveBudget,
    deniedExtensions: Set[String],
    fail: UploadViolation => Unit,
    stopped: () => Boolean,
    field: Option[String],
    filename: Option[String]
) {
  def compressed: Long = budget.compressed
  def expanded: Long   = budget.expanded

  def halted: Boolean = stopped()

  def violation(reason: UploadReason, detail: String): Unit = fail(UploadViolation(reason, detail, field, filename))

  def unreadable(detail: String): Unit = if (limits.rejectsUnreadable) violation(UploadReason.UnreadableArchive, detail)

  def read(n: Long): Unit = budget.compressed += n

  def expand(n: Long): Unit = {
    budget.expanded += n
    if (limits.maxExpandedSize > 0L && expanded > limits.maxExpandedSize)
      violation(UploadReason.ArchiveBomb, s"the archives expand past ${limits.maxExpandedSize} bytes")
    else if (limits.maxRatio > 0L && expanded > DecompressionLimits.ratioFloor && expanded > compressed * limits.maxRatio)
      violation(UploadReason.ArchiveBomb, s"the archives expand more than ${limits.maxRatio} times")
  }

  def entry(name: String): Unit = {
    budget.entries += 1
    if (limits.maxEntries > 0 && budget.entries > limits.maxEntries) violation(UploadReason.ArchiveEntries, s"more than ${limits.maxEntries} entries")
    else named(name)
  }

  /** A name an entry may be extracted under. One entry can have several. */
  def named(name: String): Unit = if (!halted) {
    if (FileName.escapes(name)) violation(UploadReason.ZipSlip, s"the entry '$name' escapes the directory it is extracted to")
    else {
      val checked = FileName.check(FileName.of(name), if (limits.checkEntryExtensions) deniedExtensions else Set.empty, Set.empty)
      checked.foreach { case (reason, detail) => violation(reason, s"archive entry '$name': $detail") }
    }
  }

  /** An entry that is a link: what it points to is not to be written through. */
  def link(name: String, target: String): Unit =
    if (!halted && FileName.linksOut(name, target)) violation(UploadReason.ZipSlip, s"the entry '$name' links to '$target', out of the directory it is extracted to")
}

/** An archive read as it streams, in one of the formats that can be: zip, gzip and tar. */
sealed trait ArchiveScanner {
  def feed(bytes: ByteString): Unit

  /** The archive is over, and should have been whole. */
  def finish(): Unit

  /** Lets go of what is held, whatever was read. */
  def close(): Unit
}

object ArchiveScanner {
  def of(format: String, depth: Int, ctx: ArchiveContext): Option[ArchiveScanner] = format match {
    case "zip"  => Some(new ZipScanner(depth, ctx))
    case "gzip" => Some(new GzipScanner(depth, ctx))
    case "tar"  => Some(new TarScanner(depth, ctx))
    case _      => None
  }
}

/**
 * A zip read as it streams, entry by entry, from its local headers.
 *
 * The central directory sits at the end of the file and a stream reaches it last, so the local
 * headers are what is read, and every entry is actually inflated: the sizes a header declares can
 * lie, the bytes an entry inflates to cannot. An entry that is itself an archive is read the same
 * way, one level deeper.
 *
 * Most tools extract what the central directory says, so it is then held to what was read: each of
 * its entries is one that was, at the same place and under the same name, and nothing comes after.
 */
final class ZipScanner(depth: Int, ctx: ArchiveContext) extends ArchiveScanner {

  // 0: a header, 1: stored data, 2: deflated data, 3: a data descriptor, 4: done, 5: the central directory, 6: past the end
  private var state                 = 0
  private var pending               = ByteString.empty
  private var remaining             = 0L
  private var descriptor            = false
  private var inflater: Inflater    = null
  private var content: Contents     = null
  private val out                   = new Array[Byte](64 * 1024)

  // where `pending` starts in the archive, and the name read at each local header, hashed: names can be long
  private var position              = 0L
  private val locals                = mutable.LongMap.empty[ByteString]
  private var directory             = -1L
  private var listed                = 0
  private var zip64End              = -1L

  // a header longer than this is not one
  private val maxHeader = 64 * 1024
  // for a route that sets no limit of its own: they are all remembered until the directory is read
  private val maxLocals = 1000000
  private val endMark   = ByteString("PK\u0005\u0006")

  private def le16(b: ByteString, i: Int): Int = (b(i) & 0xff) | ((b(i + 1) & 0xff) << 8)
  private def le32(b: ByteString, i: Int): Long = (le16(b, i) | (le16(b, i + 2) << 16)).toLong & 0xffffffffL
  private def le64(b: ByteString, i: Int): Long = le32(b, i) | (le32(b, i + 4) << 32)

  private def skip(n: Int): Unit = {
    pending = pending.drop(n)
    position += n
  }

  private def hashed(name: ByteString): ByteString = ByteString.fromArrayUnsafe(MessageDigest.getInstance("SHA-256").digest(name.toArray))

  private def decoded(name: ByteString, flags: Int): String =
    name.decodeString(if ((flags & 0x800) != 0) StandardCharsets.UTF_8 else StandardCharsets.ISO_8859_1)

  def feed(bytes: ByteString): Unit = if (!ctx.halted && state != 4) {
    pending = pending ++ bytes
    run()
  }

  /** The archive is over: an entry still open means it was cut short. */
  def finish(): Unit = {
    if (!ctx.halted && state != 4 && state != 6 && !(state == 0 && pending.isEmpty))
      ctx.unreadable(s"the archive ends inside ${if (state == 5) "its directory" else "an entry"}")
    close()
  }

  def close(): Unit = {
    if (inflater != null) {
      inflater.end()
      inflater = null
    }
    if (content != null) content.close()
    state = 4
  }

  private def stop(detail: String): Unit = {
    ctx.unreadable(detail)
    close()
  }

  private def run(): Unit = {
    var going = true
    while (going && !ctx.halted && state != 4) {
      state match {
        case 0 => going = header()
        case 1 => going = stored()
        case 2 => going = deflated()
        case 3 => going = trailer()
        case 5 => going = central()
        case 6 =>
          if (pending.nonEmpty) stop("content after its end")
          going = false
        case _ => going = false
      }
    }
  }

  private def header(): Boolean = {
    if (pending.size < 4) false
    else
      le32(pending, 0) match {
        case 0x04034b50L =>
          if (pending.size < 30) false
          else {
            val nameLength  = le16(pending, 26)
            val extraLength = le16(pending, 28)
            if (30 + nameLength + extraLength > maxHeader) {
              stop("an entry header too long to be one")
              false
            } else if (pending.size < 30 + nameLength + extraLength) false
            else {
              val flags   = le16(pending, 6)
              val method  = le16(pending, 8)
              var size    = le32(pending, 18)
              val raw     = pending.slice(30, 30 + nameLength)
              val name    = decoded(raw, flags)
              val extra   = pending.slice(30 + nameLength, 30 + nameLength + extraLength)
              if (size == 0xffffffffL) size = zip64Size(extra).getOrElse(-1L)
              locals.update(position & 0xffffffffL, hashed(raw))
              skip(30 + nameLength + extraLength)
              ctx.entry(name)
              unicodePath(extra).foreach(ctx.named)
              descriptor = (flags & 0x08) != 0
              if (ctx.halted) false
              else if (locals.size > maxLocals) {
                stop(s"more than $maxLocals entries")
                false
              }
              else if ((flags & 0x01) != 0) {
                stop(s"the entry '$name' is encrypted")
                false
              } else if (size < 0) {
                stop(s"the entry '$name' has a size nothing here reads")
                false
              } else {
                content = new Contents(depth, ctx)
                method match {
                  case 0 if descriptor && size == 0 =>
                    stop(s"the stored entry '$name' does not say how long it is")
                    false
                  case 0                            =>
                    remaining = size
                    state = 1
                    true
                  case 8                            =>
                    inflater = new Inflater(true)
                    remaining = if (descriptor && size == 0) -1L else size
                    state = 2
                    true
                  case other                        =>
                    stop(s"the entry '$name' uses compression method $other")
                    false
                }
              }
            }
          }
        // the central directory and what follows it: every entry is behind us
        case 0x02014b50L | 0x06054b50L | 0x06064b50L | 0x07064b50L | 0x05054b50L =>
          directory = position
          state = 5
          true
        case 0x08074b50L =>
          // the marker a split archive starts with
          skip(4)
          true
        case _           =>
          stop("bytes that are not a zip entry where one was expected")
          false
      }
  }

  /** The archive's own index: its entries, then where it starts and how many it has. */
  private def central(): Boolean =
    if (pending.size < 4) false
    else
      le32(pending, 0) match {
        case 0x02014b50L => whole(46, 46 + le16(pending, 28) + le16(pending, 30) + le16(pending, 32))(listing())
        case 0x05054b50L => whole(6, 6 + le16(pending, 4))(())
        case 0x06064b50L =>
          whole(56, 12 + math.min(le64(pending, 4) & Long.MaxValue, maxHeader.toLong).toInt) {
            zip64End = position
            if (le64(pending, 4) > maxHeader || le64(pending, 48) != directory) stop("a directory that is not where its end says")
          }
        case 0x07064b50L => whole(20, 20)(if (le64(pending, 8) != zip64End) stop("a directory that is not where its end says"))
        case 0x06054b50L =>
          whole(22, 22 + le16(pending, 20)) {
            val start   = le32(pending, 16)
            val count   = le16(pending, 10)
            val comment = pending.slice(22, 22 + le16(pending, 20))
            val far     = zip64End >= 0
            if (!(far && start == 0xffffffffL) && start != (directory & 0xffffffffL)) stop("a directory that is not where its end says")
            else if (!(far && count == 0xffff) && count != (listed & 0xffff)) stop("a directory that does not list what its end says")
            // tools look for the end from the last byte backwards: they would stop in the comment
            else if (UploadScanner.indexOf(comment, endMark) >= 0) stop("a second end in its comment")
            else state = 6
          }
        case _           =>
          stop("bytes that are not a directory entry where one was expected")
          false
      }

  /** Reads one record of the directory once it is whole. `length` is only asked when `least` bytes are there. */
  private def whole(least: Int, length: => Int)(read: => Unit): Boolean =
    if (pending.size < least || pending.size < length) false
    else {
      val n = length
      read
      if (state != 4) skip(n)
      !ctx.halted && state != 4
    }

  private def listing(): Unit = {
    listed += 1
    val raw    = pending.slice(46, 46 + le16(pending, 28))
    val name   = decoded(raw, le16(pending, 8))
    val extra  = pending.slice(46 + raw.size, 46 + raw.size + le16(pending, 30))
    val offset = le32(pending, 42) match {
      // the 64 bits fields are only there for the ones that are full here, sizes first
      case 0xffffffffL => field(extra, 0x0001).map(_.drop(Seq(20, 24).count(le32(pending, _) == 0xffffffffL) * 8)).filter(_.size >= 8).fold(-1L)(le64(_, 0))
      case o           => o
    }
    ctx.named(name)
    unicodePath(extra).foreach(ctx.named)
    if (!ctx.halted && !locals.get(offset & 0xffffffffL).contains(hashed(raw))) ctx.unreadable(s"its directory has an entry '$name' that is not the one found there")
  }

  /** One field of an entry's extra data. */
  private def field(extra: ByteString, id: Int): Option[ByteString] = {
    var i = 0
    while (i + 4 <= extra.size) {
      val size = le16(extra, i + 2)
      if (le16(extra, i) == id) return Some(extra.slice(i + 4, i + 4 + size))
      i += 4 + size
    }
    None
  }

  /** The compressed size from a zip64 extra field: the uncompressed size comes first in it. */
  private def zip64Size(extra: ByteString): Option[Long] = field(extra, 0x0001).filter(_.size >= 16).map(le64(_, 8))

  /** The name in UTF-8 some tools add next to one in another charset, and that others extract it under. */
  private def unicodePath(extra: ByteString): Option[String] = field(extra, 0x7075).filter(_.size > 5).map(_.drop(5).utf8String)

  private def stored(): Boolean = {
    if (remaining > 0 && pending.isEmpty) false
    else {
      val n = math.min(remaining, pending.size.toLong).toInt
      if (n > 0) {
        content.feed(pending.take(n))
        skip(n)
        remaining -= n
      }
      if (remaining == 0) {
        endEntry()
        true
      } else false
    }
  }

  private def deflated(): Boolean = {
    val available = if (remaining >= 0) math.min(remaining, pending.size.toLong).toInt else pending.size
    if (available == 0 && !inflater.finished()) {
      if (remaining == 0) stop("an entry whose compressed data ends early")
      false
    } else {
      val input = pending.take(available).toArray
      inflater.setInput(input)
      var going = true
      try {
        while (going && !ctx.halted) {
          val n = inflater.inflate(out)
          if (n > 0) content.feed(ByteString.fromArray(out, 0, n))
          else if (inflater.finished() || inflater.needsInput()) going = false
          else if (inflater.needsDictionary()) throw new DataFormatException("a preset dictionary")
        }
      } catch {
        case e: DataFormatException =>
          stop(s"an entry that does not inflate: ${e.getMessage}")
          return false
      }
      val consumed = input.length - inflater.getRemaining
      skip(consumed)
      if (remaining >= 0) remaining -= consumed
      if (ctx.halted) false
      else if (inflater.finished()) {
        inflater.end()
        inflater = null
        if (remaining > 0) {
          stop("an entry longer than what it inflates")
          false
        } else {
          endEntry()
          true
        }
      } else if (remaining == 0) {
        stop("an entry whose compressed data ends early")
        false
      } else false
    }
  }

  private def endEntry(): Unit = {
    content.finish()
    content = null
    state = if (descriptor) 3 else 0
  }

  private def trailer(): Boolean = {
    if (pending.size < 4) false
    else {
      val length = if (le32(pending, 0) == 0x08074b50L) 16 else 12
      if (pending.size < length) false
      else {
        skip(length)
        state = 0
        true
      }
    }
  }
}

/**
 * What an archive holds, one entry or the whole of a compressed file: counted against the budget, and
 * read as an archive when it is one.
 *
 * `expands` is false for what takes no more room than the archive it is in, which is a tar's.
 * `compressed` is a file compressed alone, whose tar is the same archive and not one inside it.
 */
private[upload] final class Contents(depth: Int, ctx: ArchiveContext, expands: Boolean = true, compressed: Boolean = false) {

  private var head                   = ByteString.empty
  private var nested: ArchiveScanner = null
  private var decided                = false

  def feed(bytes: ByteString): Unit = {
    if (expands) ctx.expand(bytes.size.toLong)
    if (!ctx.halted) {
      if (decided) {
        if (nested != null) nested.feed(bytes)
      } else {
        head = head ++ bytes
        // a tar is only recognised from its whole first block
        if (head.size >= 512 || (head.size >= 4 && Magic.sniff(head.take(4)).kind == "archive")) decide()
      }
    }
  }

  private def decide(): Unit = {
    decided = true
    val format = Magic.sniff(head.take(512)).format
    val level  = if (compressed && format == "tar") depth else depth + 1
    ArchiveScanner.of(format, level, ctx).foreach { scanner =>
      if (level > ctx.limits.maxDepth) ctx.violation(UploadReason.ArchiveDepth, s"archives nested more than ${ctx.limits.maxDepth} deep")
      else {
        nested = scanner
        nested.feed(head)
      }
    }
    head = ByteString.empty
  }

  def finish(): Unit = {
    if (!decided && head.nonEmpty && !ctx.halted) decide()
    if (nested != null) nested.finish()
  }

  def close(): Unit = if (nested != null) nested.close()
}

/** A compressed file: what it holds is counted piece by piece, so a bomb is stopped before it is held. */
final class GzipScanner(depth: Int, ctx: ArchiveContext) extends ArchiveScanner {

  private val decoder  = new StreamDecoder("gzip")
  private val contents = new Contents(depth, ctx, compressed = true)

  def feed(bytes: ByteString): Unit = if (!ctx.halted) {
    decoder.feed(bytes) { piece =>
      contents.feed(piece)
      !ctx.halted
    }
    if (decoder.corrupt.isDefined) ctx.unreadable("a gzip file that does not decode")
  }

  def finish(): Unit = {
    if (!ctx.halted && decoder.corrupt.isEmpty) contents.finish()
    close()
  }

  def close(): Unit = {
    decoder.close()
    contents.close()
  }
}

/**
 * A tar read as it streams, block by block.
 *
 * The name of an entry can be in its header, in a header of its own before it, or in attributes: the
 * one that is extracted is the last of these, and it is the one that counts. What tools read in
 * different ways (a sparse file, a directory that has a size) is not read.
 */
final class TarScanner(depth: Int, ctx: ArchiveContext) extends ArchiveScanner {

  // 0: a header, 1: the content of an entry, 2: a name or the attributes of the next one, 3: padding, 4: done
  private var state                 = 0
  private var pending               = ByteString.empty
  private var remaining             = 0L
  private var padding               = 0
  private var content: Contents     = null
  private var kind                  = ' '
  private var empty                 = 0
  // what precedes an entry and is about it
  private var names                 = Seq.empty[String]
  private var target                = Option.empty[String]
  private var size                  = Option.empty[Long]

  private val block         = 512
  private val maxAttributes = 1024 * 1024

  def feed(bytes: ByteString): Unit = if (!ctx.halted && state != 4) {
    pending = pending ++ bytes
    var going = true
    while (going && !ctx.halted && state != 4) {
      state match {
        case 0 => going = pending.size >= block && { header(pending.take(block)); true }
        case 1 =>
          val n = math.min(remaining, pending.size.toLong).toInt
          if (n > 0) content.feed(pending.take(n))
          pending = pending.drop(n)
          remaining -= n
          going = remaining == 0L
          if (going && !ctx.halted) {
            content.finish()
            content = null
            state = 3
          }
        case 2 =>
          going = pending.size >= remaining
          if (going) {
            attributes(pending.take(remaining.toInt))
            pending = pending.drop(remaining.toInt)
            if (state != 4) state = 3
          }
        case _ =>
          going = pending.size >= padding
          if (going) {
            pending = pending.drop(padding)
            state = 0
          }
      }
    }
  }

  def finish(): Unit = {
    if (!ctx.halted && (state == 1 || state == 2 || (state == 0 && pending.nonEmpty))) ctx.unreadable("the archive ends inside an entry")
    close()
  }

  def close(): Unit = {
    if (content != null) content.close()
    content = null
    pending = ByteString.empty
    state = 4
  }

  private def stop(detail: String): Unit = {
    ctx.unreadable(detail)
    close()
  }

  private def text(b: ByteString, from: Int, length: Int): String = b.slice(from, from + length).takeWhile(_ != 0).utf8String

  /** A number in octal, or in binary when its first bit is set. */
  private def number(b: ByteString, from: Int, length: Int): Option[Long] =
    if ((b(from) & 0x80) != 0) {
      val bytes = b.slice(from, from + length)
      Option.when((bytes(0) & 0x7f) == 0 && bytes.slice(1, length - 6).forall(_ == 0))(
        bytes.takeRight(6).foldLeft(0L)((n, x) => (n << 8) | (x & 0xff))
      )
    } else {
      val said = b.slice(from, from + length).takeWhile(_ != 0).utf8String.trim
      if (said.isEmpty) Some(0L) else scala.util.Try(java.lang.Long.parseLong(said, 8)).toOption.filter(_ >= 0)
    }

  private def header(b: ByteString): Unit =
    if (b.forall(_ == 0)) {
      pending = pending.drop(block)
      empty += 1
      // two empty blocks end it, and tools read past one that is alone
      if (empty == 2) close()
    } else if (!Magic.tarHeader(b)) stop("a tar header that does not add up")
    else {
      empty = 0
      pending = pending.drop(block)
      kind = (b(156) & 0xff).toChar
      number(b, 124, 12) match {
        case None       => stop("an entry with a size nothing here reads")
        case Some(said) =>
          kind match {
            case 'L' | 'K' | 'x' | 'X' | 'g' =>
              if (said > maxAttributes) stop("attributes too long to be some")
              else {
                follow(said)
                state = 2
              }
            case _                           => entry(b, size.getOrElse(said))
          }
      }
    }

  private def follow(length: Long): Unit = {
    remaining = length
    padding = ((block - length % block) % block).toInt
  }

  private def entry(b: ByteString, length: Long): Unit = {
    val own    = text(b, 0, 100)
    val prefix = if (b.slice(257, 263) == ByteString("ustar\u0000")) text(b, 345, 155) else ""
    val name   = names.lastOption.getOrElse(if (prefix.isEmpty) own else s"$prefix/$own")
    ctx.entry(name)
    names.foreach(ctx.named)
    if (names.isEmpty) ctx.named(own)
    val linked = target.getOrElse(text(b, 157, 100))
    names = Seq.empty
    target = None
    size = None
    if (!ctx.halted) kind match {
      case 'S' | 'M'                         => stop(s"the entry '$name' is sparse or split")
      case '1' | '2' | '3' | '4' | '5' | '6' =>
        if (length != 0L) stop(s"the entry '$name' has a size and is not a file")
        // a hard link is from the top of the archive, a symbolic one from where it is
        else if (kind == '1') ctx.link("", linked)
        else if (kind == '2') ctx.link(name, linked)
      case _                                 =>
        follow(length)
        content = new Contents(depth, ctx, expands = false)
        state = 1
    }
  }

  /** What a header of its own says of the entry after it: GNU's long names, or POSIX's `length key=value` lines. */
  private def attributes(b: ByteString): Unit = kind match {
    case 'L' => names = names :+ text(b, 0, b.size)
    case 'K' => target = Some(text(b, 0, b.size))
    case _   =>
      records(b) match {
        case None                                                                               => stop("attributes nothing here reads")
        case Some(all) if all.exists(_._1.startsWith("GNU.sparse"))                             => stop("a sparse entry")
        case Some(all) if kind == 'g' && all.exists(a => Set("path", "linkpath", "size")(a._1)) => stop("a name or a size for every entry")
        case Some(all)                                                                          =>
          names = names ++ all.collect { case ("path", v) => v }
          target = all.collect { case ("linkpath", v) => v }.lastOption.orElse(target)
          all.collect { case ("size", v) => v }.lastOption.foreach { v =>
            v.toLongOption.filter(_ >= 0) match {
              case None => stop("an entry with a size nothing here reads")
              case some => size = some
            }
          }
      }
  }

  private def records(b: ByteString): Option[Seq[(String, String)]] = {
    val found = mutable.ArrayBuffer.empty[(String, String)]
    var i     = 0
    while (i < b.size) {
      val space  = b.indexOf(' '.toByte, i)
      val length = if (space < 0 || space - i > 7) None else b.slice(i, space).utf8String.toIntOption
      length match {
        case Some(n) if n > space - i + 1 && i + n <= b.size && b(i + n - 1) == '\n' =>
          val line = b.slice(space + 1, i + n - 1)
          val eq   = line.indexOf('='.toByte)
          if (eq < 0) return None
          found += ((line.take(eq).utf8String, line.drop(eq + 1).utf8String))
          i += n
        case _                                                                        => return None
      }
    }
    Some(found.toSeq)
  }
}

/** One uploaded archive, read as it streams. */
private[upload] final class ArchiveReader(format: String, ctx: ArchiveContext) {

  private val scanner: Option[ArchiveScanner] = ArchiveScanner.of(format, 1, ctx)

  if (scanner.isEmpty) ctx.unreadable(s"a $format archive, which nothing here reads")

  def feed(bytes: ByteString): Unit = if (!ctx.halted) {
    ctx.read(bytes.size.toLong)
    scanner.foreach(_.feed(bytes))
  }

  def finish(): Unit = scanner.foreach(_.finish())

  def close(): Unit = scanner.foreach(_.close())
}
