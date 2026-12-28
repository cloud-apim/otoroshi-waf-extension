package com.cloud.apim.otoroshi.extensions.waf.api

import com.cloud.apim.otoroshi.extensions.waf.body.MediaType
import com.networknt.schema.dialect.Dialects
import com.networknt.schema.path.PathType
import com.networknt.schema.{Schema, SchemaLocation, SchemaRegistry, SchemaRegistryConfig}
import play.api.libs.json.*

import java.net.{URI, URLDecoder}
import java.nio.charset.StandardCharsets
import scala.collection.mutable.ListBuffer
import scala.util.Try

/** Something a request or a response does that its contract does not allow (API-1). */
final case class Violation(kind: String, where: String, detail: String) {

  /** What a refusal answers: the contract has no such path, no such method, no such media type. */
  def status: Int = kind match {
    case "unknown_path"           => 404
    case "method_not_allowed"     => 405
    case "unsupported_media_type" => 415
    case "body_too_large"         => 413
    case _                        => 400
  }

  def json: JsValue = Json.obj("kind" -> kind, "where" -> where, "detail" -> detail)
}

/** A schema of the contract, compiled, the types its values are read as, and the form it was written in. */
final class ContractSchema(val raw: JsValue, val types: Seq[String], val itemTypes: Seq[String], compiled: Option[Schema]) {

  /** What is wrong with a JSON document, at most `max` things. Never fails: a schema that cannot run checks nothing. */
  def check(json: String, max: Int = 5): Seq[String] = compiled.toSeq.flatMap(BoundedValidation.check(_, json, max))

  def check(value: JsValue): Seq[String] = check(Json.stringify(value))
}

/** One media type an operation accepts or answers, and its schema. */
final case class ContractMedia(range: String, schema: Option[ContractSchema]) {

  /** Whether a body of `contentType` that falls under this one is JSON its schema can judge. */
  def checks(contentType: String): Boolean = schema.isDefined && (ContractMedia.json(range) || ContractMedia.json(contentType))
}

object ContractMedia {

  def json(mediaType: String): Boolean = {
    val mt = MediaType.of(mediaType)
    mt.endsWith("/json") || mt.endsWith("+json")
  }

  /** The most specific of the declared media types a content type falls under. */
  def find(media: Seq[ContractMedia], contentType: String): Option[ContractMedia] = {
    val ct = MediaType.of(contentType)
    media
      .find(_.range == ct)
      .orElse(media.find(m => m.range.endsWith("/*") && m.range != "*/*" && ct.startsWith(m.range.dropRight(1))))
      .orElse(media.find(_.range == "*/*"))
  }
}

/** What the text of a value is read as: its types, and those of its items when it is a list. */
final case class ValueTypes(types: Seq[String], items: Seq[String] = Seq.empty)

/**
 * One parameter of an operation, and how its value is written: `style` and `explode`, as the
 * specification defines them. `properties` are those of an object, `others` what it says of the
 * properties it does not name.
 */
final case class ContractParam(
    name: String,
    in: String,
    required: Boolean,
    schema: Option[ContractSchema],
    explode: Boolean,
    style: String = "form",
    properties: Map[String, ValueTypes] = Map.empty,
    others: Option[ValueTypes] = None
) {

  import ContractParam.*

  private val types: Seq[String]  = schema.map(_.types).getOrElse(Seq.empty)
  private val untyped: Boolean    = types.forall(_ == "null")
  private val isArray: Boolean    = types.contains("array")
  private val isObject: Boolean   = types.contains("object") && types.forall(t => t == "object" || t == "null")
  private val separator: Char     = style match {
    case "pipeDelimited"  => '|'
    case "spaceDelimited" => ' '
    case _                => ','
  }

  /** An object of the query written as its properties, each a query parameter: the default of an object. */
  val spread: Boolean = in == "query" && isObject && explode && style != "deepObject"

  /** Whether a query parameter of the request is this one, or a part of it. */
  def owns(queryName: String): Boolean =
    if (style == "deepObject") queryName.startsWith(s"$name[") && queryName.endsWith("]")
    else if (spread) properties.contains(queryName) || others.isDefined
    else queryName == name

  /** What the query gives for it. `taken` are the names that other parameters have for themselves. */
  def ofQuery(query: Map[String, Seq[String]], taken: String => Boolean): ParamValue = {
    // an object with nothing in it is not written at all: its schema says whether it can be empty
    def nothing = if (required) ParamValue.Given(JsObject.empty) else ParamValue.Absent
    if (style == "deepObject") {
      val pairs = query.collect { case (n, values) if owns(n) => n.substring(name.length + 1, n.length - 1) -> values }
      if (pairs.isEmpty) nothing
      // `filter[a][b]`: the specification does not say what it means
      else if (pairs.keys.exists(_.contains('['))) ParamValue.Unread
      else written(pairs.toSeq)
    } else if (spread) {
      val own = query.filter { case (n, _) => owns(n) && !taken(n) }
      if (own.isEmpty) nothing else written(own.toSeq)
    } else ofText(query.getOrElse(name, Seq.empty))
  }

  /** The properties of an object: one that is not a list is given once, as any parameter. */
  private def written(pairs: Seq[(String, Seq[String])]): ParamValue =
    pairs
      .collectFirst { case (property, values) if values.size > 1 && single(typesOf(property)) => ParamValue.Repeated(values.size) }
      .getOrElse(ParamValue.Given(obj(pairs)))

  private def typesOf(property: String): ValueTypes = properties.get(property).orElse(others).getOrElse(ValueTypes(Seq.empty))

  /**
   * What a path, a header, or a query parameter of this name gives for it.
   *
   * Several values are several lines of a header, or a name the query has several times. A list can
   * be written that way, and nothing else: which one the backend would read is anybody's guess.
   */
  def ofText(values: Seq[String]): ParamValue = {
    // only the query repeats a name: elsewhere a list is in one text, whatever `explode` says
    def list: Seq[String] =
      if (in == "query" && explode) values else values.flatMap(_.split(separator).toSeq).map(v => if (in == "header") v.trim else v)
    val listed = isArray && (in == "header" || (in == "query" && explode))
    if (values.isEmpty) ParamValue.Absent
    // a cookie cannot repeat its name either, and the specification leaves it there
    else if (in == "cookie" && explode && (isArray || isObject)) ParamValue.Unread
    // its schema has no type: what it is given is a list, and it says whether it can be
    else if (values.size > 1 && untyped) ParamValue.Given(JsArray(values.map(JsString(_))))
    else if (values.size > 1 && !listed) ParamValue.Repeated(values.size)
    else if (isArray) ParamValue.Given(JsArray(list.map(scalar(_, schema.map(_.itemTypes).getOrElse(Seq.empty)))))
    else if (isObject) {
      val pairs = if (explode) list.map(_.split("=", 2).toSeq) else list.grouped(2).toSeq
      ParamValue.Given(if (pairs.forall(_.size == 2)) obj(pairs.map(p => p.head -> p.tail)) else JsString(values.head))
    } else ParamValue.Given(scalar(values.head, types))
  }

  private def obj(pairs: Seq[(String, Seq[String])]): JsValue = JsObject(pairs.map { case (property, values) =>
    val read = typesOf(property)
    property -> (if (read.types.contains("array") || values.size > 1) JsArray(values.map(scalar(_, read.items))) else scalar(values.headOption.getOrElse(""), read.types))
  })
}

/** What a request gives for a parameter. */
sealed trait ParamValue

object ParamValue {
  case object Absent                       extends ParamValue
  /** There is something, in a form the specification does not define: nobody can say it is wrong. */
  case object Unread                       extends ParamValue
  final case class Given(value: JsValue)   extends ParamValue
  /** Several values for what has one. */
  final case class Repeated(times: Int)    extends ParamValue
}

object ContractParam {

  // the ones of a path parameter, `.a.b` and `;name=a`, are not
  /** Whether a value of these types is one value: neither a list, nor something nobody described. */
  private def single(read: ValueTypes): Boolean = read.types.exists(_ != "null") && !read.types.contains("array")

  val readStyles: Set[String] = Set("form", "simple", "deepObject", "pipeDelimited", "spaceDelimited")

  /** A parameter arrives as text: read it as what its schema says it is, so the schema can judge it. */
  def scalar(value: String, types: Seq[String]): JsValue = {
    def number: Option[JsValue] = Try(BigDecimal(value.trim)).toOption.filter(_ => value.trim.nonEmpty).map(JsNumber(_))
    def bool: Option[JsValue]   = value.trim.toLowerCase match {
      case "true"  => Some(JsBoolean(true))
      case "false" => Some(JsBoolean(false))
      case _       => None
    }
    types.iterator
      .map {
        case "integer" | "number" => number
        case "boolean"            => bool
        case "null"               => Option.when(value.isEmpty)(JsNull)
        case _                    => None
      }
      .collectFirst { case Some(v) => v }
      .getOrElse(JsString(value))
  }
}

final case class ContractBody(required: Boolean, media: Seq[ContractMedia])

final case class ContractResponse(code: String, media: Seq[ContractMedia])

final case class ContractOperation(
    method: String,
    path: String,
    operationId: Option[String],
    params: Seq[ContractParam],
    body: Option[ContractBody],
    responses: Seq[ContractResponse],
    // API-4: the credentials the contract asks for, as alternatives of scheme families (`apiKey`,
    // `http:bearer`, `oauth2`…). None: it says nothing; an empty list: public on purpose
    security: Option[Seq[Set[String]]] = None,
    // the names an apikey can have in the query
    apikeyNames: Set[String] = Set.empty
) {

  val segments: Seq[PathSegment] = ContractPaths.split(path).map(PathSegment(_))
  /** How literal the path is, to try `/pets/mine` first, then `/pets/{name}.json`, then `/pets/{id}`. */
  val literals: Int              = segments.map(_.literal).sum

  private val queryParams: Seq[ContractParam] = params.filter(_.in == "query")

  /** Whether the contract declares a query parameter by this name. */
  def declares(queryName: String): Boolean = apikeyNames.contains(queryName) || queryParams.exists(_.owns(queryName))

  /** Whether a parameter, or an apikey, has this very name, rather than an object one of its properties. */
  def names(queryName: String): Boolean = apikeyNames.contains(queryName) || queryParams.exists(p => !p.spread && p.owns(queryName))

  /** The path parameters, decoded, when `parts` is this operation's path. */
  def matchPath(parts: Seq[String]): Option[Map[String, String]] =
    if (parts.size != segments.size) None
    else
      segments.zip(parts).foldLeft(Option(Map.empty[String, String])) {
        case (None, _)                => None
        case (Some(acc), (seg, part)) => seg.read(part).map(acc ++ _)
      }

  /** The exact status first, then its class (`2XX`), then `default`. */
  def responseFor(status: Int): Option[ContractResponse] =
    responses
      .find(_.code == status.toString)
      .orElse(responses.find(_.code.equalsIgnoreCase(s"${status / 100}XX")))
      .orElse(responses.find(_.code == "default"))

  def summary: JsValue = Json.obj(
    "method"       -> method,
    "path"         -> path,
    "operation_id" -> operationId,
    "parameters"   -> params.map(p => s"${p.in} ${p.name}${if (p.required) "" else "?"}"),
    "body"         -> body.map(b => Json.obj("required" -> b.required, "media" -> b.media.map(_.range))),
    "responses"    -> responses.map(_.code),
    "security"     -> security.map(alternatives => JsArray(alternatives.map(a => JsArray(a.toSeq.sorted.map(JsString.apply)))))
  )
}

/** A request matched to the operation it calls, and its path parameters. */
final case class ContractMatch(operation: ContractOperation, params: Map[String, String]) {

  /** The object the request is about, for the object guard: its path parameters, in order. */
  def objectId: Option[String] = {
    val ids = operation.segments.flatMap(_.params).flatMap(params.get)
    Option.when(ids.nonEmpty)(ids.mkString("/"))
  }
}

/**
 * One segment of a path of the contract: a text, a parameter, or both, as in `{name}.json`.
 *
 * `texts` is what is written around the parameters, so there is one more of them.
 */
final case class PathSegment(texts: Seq[String], params: Seq[String]) {

  val literal: Int = if (params.isEmpty) 2 else if (texts.exists(_.nonEmpty)) 1 else 0

  /** The parameters of a segment of the request, decoded, when it has the texts of this one. */
  def read(part: String): Option[Map[String, String]] = {
    val decoded = ContractPaths.decode(part)
    if (params.isEmpty) Option.when(texts.head == part || texts.head == decoded)(Map.empty)
    // as it was sent first: an encoded character is a part of a value, never of what separates two of them
    else values(part).map(_.map(ContractPaths.decode)).orElse(values(decoded)).map(params.zip(_).toMap)
  }

  // each value goes up to the first place where what follows it is found, and is never empty: one pass over the segment
  private def values(part: String): Option[Seq[String]] =
    if (!part.startsWith(texts.head)) None
    else {
      val last = params.size
      (1 to last).foldLeft(Option((Vector.empty[String], texts.head.length))) {
        case (None, _)                => None
        case (Some((found, from)), i) =>
          val end = if (i == last) Option.when(part.endsWith(texts(i)))(part.length - texts(i).length) else Some(part.indexOf(texts(i), from + 1))
          end.filter(_ > from).map(e => (found :+ part.substring(from, e), e + texts(i).length))
      }.map(_._1)
    }
}

object PathSegment {

  private val Param = "\\{([^{}]+)\\}".r

  def apply(template: String): PathSegment =
    PathSegment(Param.split(template + "\u0000").toSeq.map(_.stripSuffix("\u0000")), Param.findAllMatchIn(template).map(_.group(1)).toSeq)
}

object ContractPaths {

  def split(path: String): Seq[String] = path.takeWhile(_ != '?').split('/').toSeq.filter(_.nonEmpty)

  /** The path of a template with something in place of its parameters. */
  def sample(template: String): String =
    split(template).map(PathSegment(_)).map(s => s.texts.mkString("1")).mkString("/", "/", "")

  /** A path segment's percent-encoding undone, a `+` kept as itself. */
  def decode(segment: String): String =
    if (!segment.contains('%')) segment else Try(URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8)).getOrElse(segment)

  /**
   * Whether a path has a `.` or a `..` in it, however it is written: encoded, encoded twice, beside an
   * encoded slash, or with the `;` parameters some backends take out. Whoever normalises such a path
   * reads another one.
   */
  def climbs(path: String): Boolean =
    split(path).exists { segment =>
      val once = decode(segment)
      Seq(segment, once, decode(once)).exists(_.split(Array('/', '\\')).exists { part =>
        val name = part.takeWhile(_ != ';')
        name == "." || name == ".."
      })
    }
}

/**
 * An OpenAPI 3 document, compiled into what a request is checked against (API-1).
 *
 * Every schema is compiled once, here, by the JSON schema dialect of the document's version: 3.0
 * with its `nullable` and draft 4 numbers, 3.1 as JSON Schema 2020-12. Formats are asserted, not
 * only annotated. Nothing is fetched: a reference outside the document is reported and its schema
 * checks nothing.
 */
final class CompiledContract(
    val version: String,
    val basePath: String,
    val operations: Seq[ContractOperation],
    val warnings: Seq[String],
    // follows a schema's local reference within the document, for what reads a schema by hand
    val resolve: JsValue => JsValue = identity
) {

  private val byPath: Seq[(String, Seq[ContractOperation])] =
    operations.groupBy(_.path).toSeq.sortBy { case (_, ops) => -ops.head.literals }

  /**
   * The operation a request calls. `None` for a preflight the contract does not declare: it is the
   * browser asking, not the client calling.
   */
  def resolve(method: String, rawPath: String): Either[Violation, Option[ContractMatch]] = {
    val path     = rawPath.takeWhile(_ != '?')
    val m        = method.toUpperCase
    val relative =
      if (basePath.isEmpty) Some(path)
      else if (path == basePath || path == basePath + "/") Some("/")
      else Option.when(path.startsWith(basePath + "/"))(path.drop(basePath.length))
    relative.map(ContractPaths.split) match {
      case _ if ContractPaths.climbs(path) => Left(Violation("unknown_path", path, "a path with . or .. in it is another one for whoever normalises it"))
      case None        => Left(Violation("unknown_path", path, s"outside the contract's base path $basePath"))
      case Some(parts) =>
        val candidates = byPath.flatMap { case (_, ops) => ops.head.matchPath(parts).map(params => (ops, params)) }
        val wanted     = if (m == "HEAD") Seq("HEAD", "GET") else Seq(m)
        candidates.iterator
          .flatMap { case (ops, params) => wanted.iterator.flatMap(w => ops.find(_.method == w)).map(op => ContractMatch(op, params)) }
          .nextOption() match {
          case Some(found)              => Right(Some(found))
          case None if candidates.isEmpty => Left(Violation("unknown_path", path, "no operation of the contract has this path"))
          case None if m == "OPTIONS"   => Right(None)
          case None                     =>
            Left(Violation("method_not_allowed", s"$m $path", s"allowed: ${candidates.head._1.map(_.method).mkString(", ")}"))
        }
    }
  }

  /** What the methods allowed on a path are, for the `Allow` of a 405. */
  def allowed(rawPath: String): Seq[String] = {
    val path  = rawPath.takeWhile(_ != '?')
    val parts = ContractPaths.split(if (basePath.nonEmpty && path.startsWith(basePath)) path.drop(basePath.length) else path)
    byPath.collectFirst { case (_, ops) if ops.head.matchPath(parts).isDefined => ops.map(_.method) }.getOrElse(Seq.empty)
  }

  def checkParameters(
      m: ContractMatch,
      query: Map[String, Seq[String]],
      headers: Map[String, Seq[String]],
      rejectUnknownQuery: Boolean,
      cookies: Map[String, Seq[String]] = Map.empty
  ): Seq[Violation] = {
    val declared = m.operation.params.flatMap { p =>
      val values = p.in match {
        case "path"   => Seq(p.ofText(m.params.get(p.name).toSeq))
        case "query"  => Seq(p.ofQuery(query, m.operation.names))
        case "header" => Seq(p.ofText(headers.getOrElse(p.name.toLowerCase, Seq.empty)))
        // a browser sends one name twice when two paths have it: each value is checked on its own
        case "cookie" => cookies.get(p.name).filter(_.nonEmpty).fold(Seq(ParamValue.Absent))(_.map(v => p.ofText(Seq(ContractPaths.decode(v)))))
        case _        => Seq(ParamValue.Unread)
      }
      values.flatMap {
        case ParamValue.Absent if p.required => Seq(Violation("missing_parameter", s"${p.in} ${p.name}", "required"))
        case ParamValue.Given(json)          => p.schema.toSeq.flatMap(_.check(json)).map(msg => Violation("invalid_parameter", s"${p.in} ${p.name}", msg))
        case ParamValue.Repeated(times)      => Seq(Violation("invalid_parameter", s"${p.in} ${p.name}", s"given $times times, it has one value"))
        case _                               => Seq.empty
      }.distinct
    }
    val unknown  =
      if (!rejectUnknownQuery) Seq.empty
      else query.keys.toSeq.sorted.filterNot(m.operation.declares).map(n => Violation("unknown_parameter", s"query $n", "not in the contract"))
    declared ++ unknown
  }

  /**
   * Whether the body is acceptable as far as its presence and media type go, and the media type it
   * is then checked against, when that one is JSON with a schema.
   */
  def bodyMedia(m: ContractMatch, contentType: Option[String], hasBody: Boolean): Either[Violation, Option[ContractMedia]] =
    m.operation.body match {
      case None                                => Right(None)
      case Some(b) if !hasBody                 =>
        if (b.required) Left(Violation("missing_body", s"${m.operation.method} ${m.operation.path}", "a body is required")) else Right(None)
      case Some(b) if b.media.isEmpty          => Right(None)
      case Some(b)                             =>
        val ct = contentType.map(MediaType.of).filter(_.nonEmpty).getOrElse("application/octet-stream")
        ContractMedia.find(b.media, ct) match {
          case None        => Left(Violation("unsupported_media_type", ct, s"expected ${b.media.map(_.range).mkString(", ")}"))
          case Some(media) => Right(Option.when(media.checks(ct))(media))
        }
    }

  def checkBody(media: ContractMedia, json: String): Seq[Violation] =
    media.schema.toSeq.flatMap(_.check(json)).map(Violation("invalid_body", "body", _))

  /** Whether the status and the media type of a response are declared, and what its body is checked against. */
  def responseMedia(m: ContractMatch, status: Int, contentType: Option[String], hasBody: Boolean): Either[Violation, Option[ContractMedia]] = {
    val op = m.operation
    if (op.responses.isEmpty) Right(None)
    else
      op.responseFor(status) match {
        case None                                         => Left(Violation("undeclared_status", s"${op.method} ${op.path}", s"$status is not a declared response"))
        case Some(r) if !hasBody || r.media.isEmpty       => Right(None)
        case Some(r)                                      =>
          val ct = contentType.map(MediaType.of).filter(_.nonEmpty).getOrElse("application/octet-stream")
          ContractMedia.find(r.media, ct) match {
            case None        => Left(Violation("undeclared_media_type", s"${op.method} ${op.path} $status", s"$ct, expected ${r.media.map(_.range).mkString(", ")}"))
            case Some(media) => Right(Option.when(media.checks(ct))(media))
          }
      }
  }

  def checkResponseBody(m: ContractMatch, status: Int, media: ContractMedia, json: String): Seq[Violation] =
    media.schema.toSeq.flatMap(_.check(json)).map(Violation("invalid_response", s"${m.operation.method} ${m.operation.path} $status", _))

  def summary: JsValue = Json.obj(
    "version"    -> version,
    "base_path"  -> basePath,
    "operations" -> operations.map(_.summary),
    "warnings"   -> warnings
  )
}

object ContractCompiler {

  private val methods = Seq("get", "put", "post", "delete", "options", "head", "patch", "trace")

  // a header parameter by these names is ignored, the specification says: they are the transport's
  private val transportHeaders = Set("accept", "content-type", "authorization")

  /** JSON or YAML, into a document. */
  def parse(spec: String): Either[String, JsObject] = {
    val text = spec.trim
    if (text.isEmpty) Left("the contract is empty")
    else
      Try {
        if (text.startsWith("{")) Json.parse(text)
        else {
          val yaml = new com.fasterxml.jackson.databind.ObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
          Json.parse(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(yaml.readTree(text)))
        }
      }.toEither.left.map(e => s"neither JSON nor YAML: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName).linesIterator.nextOption().getOrElse("")}").flatMap {
        case o: JsObject => Right(o)
        case _           => Left("the contract is not an object")
      }
  }

  def compile(spec: String, basePath: String = ""): Either[String, CompiledContract] = parse(spec).flatMap(compile(_, basePath))

  def compile(doc: JsObject, basePathOverride: String): Either[String, CompiledContract] =
    (doc \ "openapi").asOpt[String] match {
      case None if (doc \ "swagger").isDefined => Left("a Swagger 2 document: convert it to OpenAPI 3 first")
      case None                                => Left("not an OpenAPI document: it has no openapi version")
      case Some(v) if !v.startsWith("3.")      => Left(s"OpenAPI $v is not supported, only 3.0 and 3.1")
      case Some(version)                       => Right(new Compilation(doc, version, basePathOverride).result())
    }

  /** A local reference, `#/components/schemas/Pet`, followed into the document. */
  def pointer(doc: JsValue, ref: String): Option[JsValue] =
    if (!ref.startsWith("#")) None
    else {
      val tokens = ref.drop(1).split('/').toSeq.filter(_.nonEmpty).map(t => ContractPaths.decode(t.replace("~1", "/").replace("~0", "~")))
      tokens.foldLeft(Option(doc)) {
        case (Some(o: JsObject), t) => o.value.get(t)
        case (Some(a: JsArray), t)  => t.toIntOption.flatMap(i => a.value.lift(i))
        case _                      => None
      }
    }

  /** Follows local references within `doc`, a few levels deep at most; an unresolvable one is an empty schema. */
  def resolver(doc: JsValue): JsValue => JsValue = {
    def follow(node: JsValue, depth: Int): JsValue = node match {
      case o: JsObject if depth < 16 =>
        (o \ "$ref").asOpt[String] match {
          case None      => o
          case Some(ref) => pointer(doc, ref).map(follow(_, depth + 1)).getOrElse(JsObject.empty)
        }
      case other                     => other
    }
    follow(_, 0)
  }

  private val Variable = "\\{([^{}]+)\\}".r

  /**
   * The path of the first server, when it has one: what the contract's paths are relative to. Its
   * variables have their default. With it, what is worth saying of them.
   */
  private def serverPath(doc: JsObject): (String, Option[String]) = {
    val server                       = doc \ "servers" \ 0
    val template                     = (server \ "url").asOpt[String].map(_.trim).getOrElse("")
    def default(name: String)        = (server \ "variables" \ name \ "default").asOpt[String]
    def variables(text: String)      = Variable.findAllMatchIn(text).map(_.group(1)).toSeq.distinct
    def pathOf(url: String)          = (if (url.startsWith("/")) Some(url) else Try(Option(new URI(url).getPath)).toOption.flatten).getOrElse("").stripSuffix("/")
    def filled(value: String => String) = Variable.replaceAllIn(template, m => java.util.regex.Matcher.quoteReplacement(value(m.group(1))))
    variables(template).filter(default(_).isEmpty) match {
      case Seq()   =>
        // the variables of the path are the ones a request can have another value for
        val path   = pathOf(filled(name => default(name).getOrElse("")))
        val inPath = variables(template).filter(name => pathOf(filled(n => if (n == name) "0" else default(n).getOrElse(""))) != path)
        (path, Option.when(inPath.nonEmpty)(s"the base path is $path, with the default of ${inPath.mkString(", ")}: set base_path for another"))
      case missing => ("", Some(s"the url of the server is not read, ${missing.mkString(", ")} has no default: set base_path"))
    }
  }

  private final class Compilation(doc: JsObject, version: String, basePathOverride: String) {

    private val warnings = ListBuffer.empty[String]
    private val pending  = ListBuffer.empty[JsValue]
    private val types    = ListBuffer.empty[(Seq[String], Seq[String])]

    private def resolve(node: JsValue, depth: Int = 0): JsValue = node match {
      case o: JsObject if depth < 16 =>
        (o \ "$ref").asOpt[String] match {
          case None      => o
          case Some(ref) =>
            pointer(doc, ref) match {
              case Some(target) => resolve(target, depth + 1)
              case None         =>
                warnings += s"$ref cannot be resolved within the document"
                JsObject.empty
            }
        }
      case other                     => other
    }

    /** The types a schema's values are, looking through references and compositions. */
    private def typesOf(node: JsValue, depth: Int = 0): Seq[String] = resolve(node) match {
      case o: JsObject if depth < 8 =>
        val own = (o \ "type").asOpt[String].toSeq ++ (o \ "type").asOpt[Seq[String]].getOrElse(Seq.empty)
        if (own.nonEmpty) own.filterNot(_ == "null") ++ own.filter(_ == "null")
        else Seq("allOf", "oneOf", "anyOf").flatMap(k => (o \ k).asOpt[Seq[JsValue]].getOrElse(Seq.empty)).flatMap(typesOf(_, depth + 1)).distinct
      case _                        => Seq.empty
    }

    /** Registers a schema to compile once the bundle is complete; returns where its compiled form lands. */
    private def schema(node: JsValue): Int = {
      pending += node
      val itemTypes = (resolve(node) \ "items").toOption.map(typesOf(_)).getOrElse(Seq.empty)
      types += ((typesOf(node), itemTypes))
      pending.size - 1
    }

    private def valueTypes(node: JsValue): ValueTypes =
      ValueTypes(typesOf(node), (resolve(node) \ "items").toOption.map(typesOf(_)).getOrElse(Seq.empty))

    /** The properties of an object, looking through references and compositions, and what it says of the others. */
    private def propertiesOf(node: JsValue, depth: Int = 0): (Map[String, ValueTypes], Option[ValueTypes]) = resolve(node) match {
      case o: JsObject if depth < 8 =>
        val parts  = Seq("allOf", "oneOf", "anyOf").flatMap(k => (o \ k).asOpt[Seq[JsValue]].getOrElse(Seq.empty)).map(propertiesOf(_, depth + 1))
        val own    = (o \ "properties").asOpt[JsObject].map(_.value.toMap.view.mapValues(valueTypes).toMap).getOrElse(Map.empty)
        val others = (o \ "additionalProperties").toOption.collect {
          case schema: JsObject                  => valueTypes(schema)
          case b: JsBoolean if b.value           => ValueTypes(Seq.empty)
        }
        (parts.map(_._1).foldLeft(Map.empty[String, ValueTypes])(_ ++ _) ++ own, others.orElse(parts.flatMap(_._2).headOption))
      case _                        => (Map.empty, None)
    }

    // what each security scheme of the contract is, as the family a deployed plugin is compared with
    private lazy val schemes: Map[String, String] =
      (doc \ "components" \ "securitySchemes").asOpt[JsObject].map(_.value.toMap).getOrElse(Map.empty).map { case (name, raw) =>
        val s = resolve(raw)
        name -> ((s \ "type").asOpt[String].getOrElse("") match {
          case "http" => s"http:${(s \ "scheme").asOpt[String].getOrElse("").toLowerCase}"
          case other  => other
        })
      }

    // the ones that are an apikey of the query, and the name it has there
    private lazy val queryApikeys: Map[String, String] =
      (doc \ "components" \ "securitySchemes").asOpt[JsObject].map(_.value.toMap).getOrElse(Map.empty).flatMap { case (name, raw) =>
        val s = resolve(raw)
        Option.when((s \ "type").asOpt[String].contains("apiKey") && (s \ "in").asOpt[String].contains("query"))((s \ "name").asOpt[String]).flatten.map(name -> _)
      }

    /** The names of the query an operation takes an apikey in. All of them when nothing says which it asks for. */
    private def apikeyNames(op: JsValue): Set[String] =
      (op \ "security").toOption.orElse((doc \ "security").toOption).flatMap(_.asOpt[Seq[JsObject]]) match {
        case None               => queryApikeys.values.toSet
        case Some(requirements) => requirements.flatMap(_.keys).flatMap(queryApikeys.get).toSet
      }

    private def security(node: JsValue): Option[Seq[Set[String]]] =
      node.asOpt[Seq[JsObject]].map(_.map(requirement => requirement.keys.toSet.map(name => schemes.getOrElse(name, name))))

    private def media(content: JsValue): Seq[(String, Option[Int])] =
      content.asOpt[JsObject].map(_.value.toSeq).getOrElse(Seq.empty).map { case (range, m) =>
        (MediaType.of(range), (resolve(m) \ "schema").toOption.map(schema))
      }

    def result(): CompiledContract = {
      val securities = ListBuffer.empty[(Option[Seq[Set[String]]], Set[String])]
      val draft = ListBuffer.empty[(String, String, Option[String], Seq[(ContractParam, Option[Int])], Option[(Boolean, Seq[(String, Option[Int])])], Seq[(String, Seq[(String, Option[Int])])])]
      (doc \ "paths").asOpt[JsObject].map(_.value.toSeq).getOrElse(Seq.empty).foreach { case (path, rawItem) =>
        val item       = resolve(rawItem)
        val pathParams = (item \ "parameters").asOpt[Seq[JsValue]].getOrElse(Seq.empty).map(resolve(_))
        methods.foreach { method =>
          (item \ method).toOption.map(resolve(_)).foreach { op =>
            val opParams = (op \ "parameters").asOpt[Seq[JsValue]].getOrElse(Seq.empty).map(resolve(_))
            def key(p: JsValue) = ((p \ "name").asOpt[String].getOrElse(""), (p \ "in").asOpt[String].getOrElse(""))
            val merged = (pathParams.filterNot(p => opParams.exists(o => key(o) == key(p))) ++ opParams).filter(p => key(p)._1.nonEmpty)
            val params = merged
              .filterNot(p => key(p)._2 == "header" && transportHeaders.contains(key(p)._1.toLowerCase))
              .map { p =>
                val (name, in) = key(p)
                val style      = (p \ "style").asOpt[String].getOrElse(if (in == "query" || in == "cookie") "form" else "simple")
                val read       = ContractParam.readStyles.contains(style)
                if (!read) warnings += s"$in $name is not checked: its style, $style, is not read"
                if ((p \ "content").isDefined) warnings += s"$in $name is not checked: it is described by a content"
                val (properties, others) = (p \ "schema").toOption.map(propertiesOf(_)).getOrElse((Map.empty, None))
                val param      = ContractParam(
                  name = name,
                  in = in,
                  required = in == "path" || (p \ "required").asOpt[Boolean].getOrElse(false),
                  schema = None,
                  explode = (p \ "explode").asOpt[Boolean].getOrElse(style == "form"),
                  style = style,
                  properties = properties,
                  others = others
                )
                (param, (p \ "schema").toOption.filter(_ => read).map(schema))
              }
            val body = (op \ "requestBody").toOption.map(resolve(_)).map { b =>
              ((b \ "required").asOpt[Boolean].getOrElse(false), media((b \ "content").getOrElse(JsObject.empty)))
            }
            val responses = (op \ "responses").asOpt[JsObject].map(_.value.toSeq).getOrElse(Seq.empty).map { case (code, r) =>
              (code, media((resolve(r) \ "content").getOrElse(JsObject.empty)))
            }
            draft += ((method.toUpperCase, path, (op \ "operationId").asOpt[String], params, body, responses))
            securities += (((op \ "security").toOption.flatMap(security).orElse((doc \ "security").toOption.flatMap(security)), apikeyNames(op)))
          }
        }
      }
      val compiled = compileAll()
      def at(i: Option[Int]): Option[ContractSchema] = i.map(n => new ContractSchema(pending(n), types(n)._1, types(n)._2, compiled(n)))
      val operations = draft.toSeq.zip(securities).map { case ((method, path, operationId, params, body, responses), (security, apikeyNames)) =>
        ContractOperation(
          method = method,
          path = path,
          operationId = operationId,
          params = params.map { case (param, s) => param.copy(schema = at(s)) },
          body = body.map { case (required, ms) => ContractBody(required, ms.map { case (range, s) => ContractMedia(range, at(s)) }) },
          responses = responses.map { case (code, ms) => ContractResponse(code, ms.map { case (range, s) => ContractMedia(range, at(s)) }) },
          security = security,
          apikeyNames = apikeyNames
        )
      }
      if (operations.isEmpty) warnings += "the contract declares no operation: every request is outside it"
      val basePath = Option(basePathOverride.trim).filter(_.nonEmpty).map(p => ("/" + p.stripPrefix("/")).stripSuffix("/")).getOrElse {
        val (path, warning) = serverPath(doc)
        warnings ++= warning
        path
      }
      new CompiledContract(version, basePath, operations, warnings.distinct.toSeq, resolver(doc))
    }

    /**
     * Every schema of the contract, in one document beside the contract's own, so that a reference
     * anywhere in it resolves the way it does in the contract, and the components exist once.
     */
    private def compileAll(): IndexedSeq[Option[Schema]] =
      if (pending.isEmpty) IndexedSeq.empty
      else {
        val iri      = s"https://contracts.cloud-apim.local/${java.util.UUID.randomUUID()}.json"
        val bundle   = doc ++ Json.obj("x-cloud-apim-schemas" -> JsObject(pending.zipWithIndex.map { case (s, i) => s"s$i" -> s }))
        val dialect  = if (version.startsWith("3.1")) Dialects.getOpenApi31 else Dialects.getOpenApi30
        // messages in English whatever the JVM's locale: they end up in events and in refusals
        val config   = SchemaRegistryConfig.builder().pathType(PathType.JSON_POINTER).formatAssertionsEnabled(true).locale(java.util.Locale.ENGLISH).build()
        val registry = SchemaRegistry.withDefaultDialect(
          dialect,
          b => { b.schemaRegistryConfig(config).schemas(java.util.Map.of(iri, Json.stringify(bundle))); () }
        )
        pending.indices.map { i =>
          Try {
            val s = registry.getSchema(SchemaLocation.of(s"$iri#/x-cloud-apim-schemas/s$i"))
            s.initializeValidators()
            s
          }.fold(
            e => {
              warnings += s"a schema cannot be compiled: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}"
              None
            },
            Some(_)
          )
        }
      }
  }
}
