package com.cloud.apim.otoroshi.extensions.waf.rules

import com.cloud.apim.seclang.model.{CompiledProgram, RequestContext, RuntimeState, SecLangIntegration, SecLangPreset}

import scala.concurrent.duration.FiniteDuration

/**
 * What rules see of the environment of the process, through the `ENV` collection.
 *
 * It holds the secrets of the gateway, and one selector, with a regular expression for a name, can ask
 * for all of it. So the rules of a config see the variables they name, one by one, and nothing else: a
 * regular expression picks among those, unless it spells one name out. Rules that run outside of a
 * config, for a test or a preview, see none.
 */
object RuleEnvironment {

  private val Named   = """(?i)\bENV:['"]?([a-z_][a-z0-9_.\-]*)""".r
  private val Spelled = """(?i)\bENV:['"]?/\^?([a-z_][a-z0-9_]*)\$?/""".r

  def of(rules: Seq[String], environment: => Map[String, String] = sys.env): Map[String, String] = {
    def found(name: scala.util.matching.Regex) = rules.flatMap(rule => name.findAllMatchIn(rule).map(_.group(1))).toSet
    val named   = found(Named)
    val spelled = found(Spelled)
    if (named.isEmpty && spelled.isEmpty) Map.empty
    else {
      val all = environment
      // the engine looks a plain name up in lower case, and the variables of a process rarely are
      all.view.filterKeys(k => named(k) || spelled(k)).toMap ++ named.flatMap(n => all.get(n).map(n.toLowerCase -> _))
    }
  }
}

/** An integration that is the one it wraps, caches included, but for the environment. */
final class WithEnvironment(underlying: SecLangIntegration, environment: Map[String, String]) extends SecLangIntegration {
  override def logDebug(msg: String): Unit = underlying.logDebug(msg)
  override def logInfo(msg: String): Unit = underlying.logInfo(msg)
  override def logAudit(msg: String): Unit = underlying.logAudit(msg)
  override def logError(msg: String): Unit = underlying.logError(msg)

  override def getEnv: Map[String, String] = environment

  // a compiled program holds the rules and nothing of the environment, so it can be shared
  override def getExternalPreset(name: String): Option[SecLangPreset] = underlying.getExternalPreset(name)
  override def getCachedProgram(key: String): Option[CompiledProgram] = underlying.getCachedProgram(key)
  override def putCachedProgram(key: String, program: CompiledProgram, ttl: FiniteDuration): Unit = underlying.putCachedProgram(key, program, ttl)
  override def removeCachedProgram(key: String): Unit = underlying.removeCachedProgram(key)

  override def audit(ruleId: Int, context: RequestContext, state: RuntimeState, phase: Int, msg: String, logdata: List[String]): Unit =
    underlying.audit(ruleId, context, state, phase, msg, logdata)

  override def geoLookup(address: String): Option[Map[String, String]] = underlying.geoLookup(address)
  override def rblLookup(address: String, zone: String): Boolean = underlying.rblLookup(address, zone)
}
