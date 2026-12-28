package com.cloud.apim.otoroshi.extensions.waf.tuning

import play.api.libs.json.*

/**
 * The one input a rule objected to.
 *
 * Tuning lives or dies on this distinction. "Rule 942100 fired on this route" only supports turning
 * 942100 off; "rule 942100 fired on `ARGS:comment`" supports leaving it armed everywhere except one
 * parameter of one endpoint. The second is a tuning session, the first is how people end up
 * disabling the WAF.
 */
final case class MatchedTarget(collection: String, member: Option[String]) {

  /** The name SecLang uses for it, and the one an exclusion has to be written against. */
  def full: String = member.map(m => s"$collection:$m").getOrElse(collection)

  /**
   * Whether excluding it means anything.
   *
   * `TX` and the `MATCHED_*` family are the engine's own scratch space, not something a caller
   * sent — an exclusion aimed at one of them would be written, would compile, and would protect
   * nothing. Rules that report a match there are saying "an earlier rule matched", and the tuning
   * belongs on that earlier rule.
   */
  def excludable: Boolean =
    member.isDefined && !MatchedTarget.internalCollections.contains(collection)

  /**
   * Whether an exclusion can name it.
   *
   * The caller names the parameter, and an exclusion writes that name in the middle of a rule, where
   * a comma starts another action, a quote ends the argument and `/…/` is a pattern over every
   * member. Only a name made of what names are made of is written: for anything else the options are
   * the ones that name no input.
   */
  def writable: Boolean =
    member.forall(m => MatchedTarget.writableMember.matches(m)) || MatchedTarget.declaredMembers.contains(full)

  def json: JsValue = Json.obj(
    "collection" -> collection,
    "member"     -> member,
    "full"       -> full,
    "excludable" -> (excludable && writable)
  )
}

object MatchedTarget {

  /** Scratch space rather than caller input — see [[MatchedTarget.excludable]]. */
  val internalCollections: Set[String] =
    Set("TX", "MATCHED_VAR", "MATCHED_VARS", "MATCHED_VAR_NAME", "MATCHED_VARS_NAMES", "ENV", "GEO", "RULE")

  /**
   * The collections a request actually carries.
   *
   * A name that is not one of them is treated as "could not tell" rather than trusted, and the
   * preview re-checks the result regardless.
   */
  val knownCollections: Set[String] = Set(
    "ARGS", "ARGS_NAMES", "ARGS_GET", "ARGS_GET_NAMES", "ARGS_POST", "ARGS_POST_NAMES",
    "REQUEST_HEADERS", "REQUEST_HEADERS_NAMES", "REQUEST_COOKIES", "REQUEST_COOKIES_NAMES",
    "REQUEST_BODY", "REQUEST_URI", "REQUEST_URI_RAW", "REQUEST_LINE", "REQUEST_FILENAME",
    "REQUEST_BASENAME", "REQUEST_METHOD", "REQUEST_PROTOCOL", "QUERY_STRING", "PATH_INFO",
    "RESPONSE_BODY", "RESPONSE_HEADERS", "RESPONSE_HEADERS_NAMES", "RESPONSE_STATUS",
    "FILES", "FILES_NAMES", "MULTIPART_PART_HEADERS", "XML"
  ) ++ internalCollections

  /** What a member can be called for an exclusion to name it — see [[MatchedTarget.writable]]. */
  private val writableMember = """[\p{L}\p{N}_.\-\[\]$@+~:]{1,128}""".r

  /** Members named by the rules and not by the caller, in a syntax of their own. */
  private val declaredMembers: Set[String] = Set("XML:/*", "XML://@*")

  /** `ARGS:comment` or `REQUEST_URI`. */
  def parse(name: String): Option[MatchedTarget] = {
    val trimmed = name.trim
    if (trimmed.isEmpty) None
    else {
      val (col, rest) = trimmed.indexOf(':') match {
        case -1  => (trimmed, None)
        case idx => (trimmed.substring(0, idx), Some(trimmed.substring(idx + 1)))
      }
      val collection = col.toUpperCase
      // a keyless collection is reported as `ARGS:` by rules that name one explicitly, and an empty
      // member is not something an exclusion can be written against
      Option.when(knownCollections.contains(collection))(
        MatchedTarget(collection, rest.map(_.trim).filter(_.nonEmpty))
      )
    }
  }
}

/** The input a match was on, as the engine names it, with the value the rule saw there. */
final case class MatchedInput(target: MatchedTarget, value: Option[String])

/**
 * The input of each match of an exchange, read in the transaction the engine evaluates with.
 *
 * The log line of a match says it too — `Matched Data: %{TX.0} found within %{MATCHED_VAR_NAME}:
 * %{MATCHED_VAR}` — but between two things the caller wrote: a value holding ` found within
 * ARGS:other: `, or a parameter called `other: x`, reads there as a match on `other`. So the line
 * only says which match it is, and the name comes from the variable the rule printed.
 *
 * The engine logs a match on the thread that evaluates, right after setting these variables, and the
 * next match overwrites them: they are read at that moment, through [[MatchedInputs.logged]].
 *
 * A rule whose line follows no such convention yields nothing, and its exclusions are then limited
 * to the ones that name no input.
 */
final class MatchedInputs(tx: scala.collection.Map[String, String]) {

  private val inputs = new scala.collection.concurrent.TrieMap[String, MatchedInput]()

  /** Runs one evaluation, listening to what the engine logs meanwhile. */
  def listen[A](evaluation: => A): A = {
    val previous = MatchedInputs.listening.get()
    MatchedInputs.listening.set(this)
    try evaluation
    finally MatchedInputs.listening.set(previous)
  }

  /** The input of the first match these lines are about. */
  def of(logs: Seq[String]): Option[MatchedInput] = logs.iterator.flatMap(inputs.get).nextOption()

  private def read(line: String): Unit =
    if (line.contains(MatchedInputs.marker)) {
      // a rule that keeps matching in a chain saves the name first, under its own id
      val saved = MatchedInputs.ruleId.findFirstMatchIn(line).map(m => s"${m.group(1)}_").toSeq
      (saved :+ "").iterator
        .flatMap(prefix => tx.get(s"${prefix}matched_var_name").map(name => (name, tx.get(s"${prefix}matched_var"))))
        .find { case (name, _) => line.contains(s"${MatchedInputs.marker}$name") }
        .foreach { case (name, value) =>
          MatchedTarget.parse(name).foreach { target =>
            inputs.put(line, MatchedInput(target, value.map(_.trim.take(MatchedInputs.maxValue)).filter(_.nonEmpty)))
          }
        }
    }
}

object MatchedInputs {

  private val marker = " found within "

  /** The engine writes it before anything of the rule, and a request line holds no space to forge it. */
  private val ruleId = """\[id "(\d+)"\]""".r

  /**
   * How much of a value is kept.
   *
   * Capped, because it is caller-controlled and ends up in a store, an api response and a preview.
   * It carries no more than the event already emits, and it is what lets the preview replay the
   * actual false positive rather than a stand-in.
   */
  private val maxValue = 200

  private val listening = new ThreadLocal[MatchedInputs]()

  /** Called by the integration for every line the engine logs, whether or not it is printed. */
  def logged(line: String): Unit = Option(listening.get()).foreach(_.read(line))
}
