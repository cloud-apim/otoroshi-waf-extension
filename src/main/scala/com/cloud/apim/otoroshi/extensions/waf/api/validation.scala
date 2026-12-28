package com.cloud.apim.otoroshi.extensions.waf.api

import com.networknt.schema.{Error, ExecutionConfig, ExecutionContext, InputFormat, OutputFormat, Schema}

import scala.jdk.CollectionConverters.*
import scala.util.control.NoStackTrace
import scala.util.{Failure, Success, Try}

/**
 * Runs a schema on a document that anybody may have sent (API-1).
 *
 * A schema that refers to itself in a `oneOf` or an `anyOf` is tried once per branch at each level of
 * the document, and the library keeps the errors of all of them: a few dozen characters can be worth
 * hours, and all the memory there is. So the work is counted, by keyword tried, against the size of
 * the document, no more errors are kept than what is told of them, and a document nested too deep is
 * not tried at all.
 */
private[api] object BoundedValidation {

  /** No API nests its documents that deep, and the validator takes some stack at each level. */
  val MaxDepth: Int = 128

  // what a small document may cost, and what each character adds: five times what a document takes
  // against twenty branches of ten properties each
  private val BaseSteps: Long = 200000L
  private val CharSteps: Long = 50L

  private object TooMuch extends RuntimeException("too much to try") with NoStackTrace

  private final class Bounded(config: ExecutionConfig, steps: Long, max: Int) extends ExecutionContext(config) {

    private var left: Long = steps

    private def step(): Unit = {
      left -= 1L
      if (left < 0L) throw TooMuch
    }

    override def evaluationPathAddLast(token: String): Unit = { step(); super.evaluationPathAddLast(token) }

    override def evaluationPathAddLast(token: Int): Unit = { step(); super.evaluationPathAddLast(token) }

    // whether there are errors is what decides, how many is only for the reader
    override def addError(error: Error): Unit = if (getErrors.size < max) super.addError(error)

    // each branch has its own list, and they are put together level after level
    override def setErrors(errors: java.util.List[Error]): Unit = {
      if (errors.size > max) errors.subList(max, errors.size).clear()
      super.setErrors(errors)
    }
  }

  /** What is wrong with `json`, at most `max` things. What cannot be tried within the bounds is wrong. */
  def check(schema: Schema, json: String, max: Int): Seq[String] =
    if (deeperThan(json, MaxDepth)) Seq(s"nested more than $MaxDepth levels deep, it cannot be checked")
    else
      Try {
        val context = new Bounded(schema.createExecutionContext().getExecutionConfig, BaseSteps + CharSteps * json.length, max)
        schema.validate(context, json, InputFormat.JSON, OutputFormat.DEFAULT).asScala.toSeq
      } match {
        case Success(errors)  =>
          errors.take(max).map { e =>
            val at = Option(e.getInstanceLocation).map(_.toString).filter(l => l.nonEmpty && l != "/").map(l => s"$l: ").getOrElse("")
            s"$at${e.getMessage}"
          }
        case Failure(TooMuch) => Seq("too many ways to match its schema, it cannot be checked")
        case Failure(_)       => Seq("not valid JSON")
      }

  /** Whether the text opens more than `max` objects and arrays, one in the other. */
  def deeperThan(json: String, max: Int): Boolean = {
    var depth  = 0
    var i      = 0
    var text   = false
    while (i < json.length && depth <= max) {
      val c = json.charAt(i)
      if (text) {
        if (c == '\\') i += 1 else if (c == '"') text = false
      } else if (c == '"') text = true
      else if (c == '{' || c == '[') depth += 1
      else if (c == '}' || c == ']') depth -= 1
      i += 1
    }
    depth > max
  }
}
