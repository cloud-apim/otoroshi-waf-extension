package com.cloud.apim.otoroshi.extensions.waf.body

import com.cloud.apim.seclang.impl.utils.MultipartVars
import com.cloud.apim.seclang.model.{ByteString as SecByteString, RequestContext}
import com.fasterxml.jackson.core.JsonFactory

import scala.util.Try

/**
 * Whether the rule engine could read a body as what its content type says.
 *
 * The rules read the fields of a json, an xml, or a multipart body, not its bytes: one the engine does
 * not parse has no field, no rule matches it, and it looks clean. Parsers do not all refuse the same
 * things, so the backend may well read it. The answer comes from the context the engine evaluates,
 * and so from the parser it uses.
 */
object ParsedBody {

  private val json = new JsonFactory()

  private val byteOrderMark = "\uFEFF"

  // every value given to the parameter, continuations (`boundary*0=`) included, quoted ones read whole
  private val boundaries = """(?i)(?:^|[;,\s])boundary(\*[0-9*]*)?\s*=\s*(?:"([^"]*)"|([^;,\s]*))""".r

  /** A byte order mark says nothing, parsers skip it or refuse it: the engine is given the document. */
  def withoutMark(ctx: RequestContext): RequestContext = ctx.body match {
    case Some(body) if (ctx.isJson || ctx.isXml) && body.utf8String.startsWith(byteOrderMark) =>
      ctx.copy(body = Some(SecByteString(body.utf8String.substring(1))))
    case _                                                                                    => ctx
  }

  /** `truncated` when the engine only has the head of the body, which then does not have to parse. */
  def unread(ctx: RequestContext, truncated: Boolean): Boolean = ctx.body.map(_.utf8String).filterNot(_.isBlank).exists { text =>
    if (ctx.isMultipartFormData) {
      boundaryOf(ctx.contentType.getOrElse("")) match {
        case None           => true
        case Some(boundary) => !truncated && !text.startsWith(s"--$boundary") && !text.contains(s"\n--$boundary")
      }
    } else if (truncated) false
    else if (ctx.isJson) ctx.jsonBody.isEmpty || hasMore(text)
    else if (ctx.isXml) ctx.xmlBody.forall(_.isEmpty)
    else false
  }

  /** The boundary of a multipart body, when there is one and the engine reads the same. */
  private def boundaryOf(contentType: String): Option[String] = {
    val found = boundaries.findAllMatchIn(contentType).toSeq
    val known = found.map(m => Option(m.group(2)).getOrElse(m.group(3))).distinct
    if (found.exists(_.group(1) != null) || known.size != 1) None
    else MultipartVars.boundaryFromContentType(Some(contentType)).filter(known.contains)
  }

  // the parser stops at the end of the first document: what comes next is in no field
  private def hasMore(text: String): Boolean = Try {
    val parser = json.createParser(text)
    try {
      parser.nextToken()
      parser.skipChildren()
      parser.nextToken() != null
    } finally parser.close()
  }.getOrElse(true)
}
