package otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.plugins

import com.cloud.apim.seclang.model.*
import com.cloud.apim.seclang.scaladsl.SecLang
import com.cloud.apim.seclang.scaladsl.coreruleset.EmbeddedCRSPreset
import play.api.libs.json.Json

/**
 * The WAF now contributes to the shared threat score. These tests pin the two properties that
 * matter: the contribution is additive, and nothing about the plugin's own blocking decision
 * depends on it.
 */
class WafFabricSuite extends munit.FunSuite {

  private def event(ruleId: Int) = MatchEvent(Some(ruleId), Some("msg"), List.empty, 2, "raw")
  private val defaults           = CloudApimWafConfigRef("waf-config_x")

  test("a route configured before the fabric existed reads with safe defaults") {
    val old = CloudApimWafConfigRef.format.reads(Json.obj("ref" -> "waf-config_x")).get
    assertEquals(old.ref, "waf-config_x")
    assertEquals(old.contribute, true, "an existing route starts contributing without being edited")
    assertEquals(old.blockWeight, 50)
    assertEquals(old.matchWeight, 20)
  }

  test("the config round-trips") {
    val cfg  = CloudApimWafConfigRef("r", contribute = false, blockWeight = 90, matchWeight = 5)
    val back = CloudApimWafConfigRef.format.reads(CloudApimWafConfigRef.format.writes(cfg)).get
    assertEquals(back, cfg)
  }

  test("a clean request contributes nothing") {
    val result = EngineResult(Disposition.Continue, List.empty)
    assertEquals(CloudApimWafFabric.signalFor(result, defaults), None)
  }

  test("a match that did not block still contributes — this is the point of the fabric") {
    val result = EngineResult(Disposition.Continue, List(event(942100)))
    val signal = CloudApimWafFabric.signalFor(result, defaults).get
    assertEquals(signal.tag, "waf:match")
    assertEquals(signal.weight, 20)
    assert(signal.detail.get.contains("without blocking"))
    assert(signal.detail.get.contains("942100"))
  }

  test("a block decision contributes the heavier weight") {
    val result = EngineResult(Disposition.Block(403, Some("sqli"), Some(942100)), List(event(942100)))
    val signal = CloudApimWafFabric.signalFor(result, defaults).get
    assertEquals(signal.tag, "waf:blocked")
    assertEquals(signal.weight, 50)
    assertEquals(signal.source, "waf.seclang")
  }

  test("weights are configurable per route") {
    val cfg    = defaults.copy(blockWeight = 100, matchWeight = 1)
    val block  = EngineResult(Disposition.Block(403, None, None), List(event(1)))
    val match_ = EngineResult(Disposition.Continue, List(event(1)))
    assertEquals(CloudApimWafFabric.signalFor(block, cfg).get.weight, 100)
    assertEquals(CloudApimWafFabric.signalFor(match_, cfg).get.weight, 1)
  }

  test("contribution can be switched off without touching the waf's own behaviour") {
    val result = EngineResult(Disposition.Block(403, None, None), List(event(942100)))
    assertEquals(CloudApimWafFabric.signalFor(result, defaults.copy(contribute = false)), None)
  }

  test("rule ids are deduplicated and the detail stays readable") {
    val result = EngineResult(
      Disposition.Continue,
      List(event(1), event(1), event(2), event(3), event(4), event(5), event(6), event(7))
    )
    val detail = CloudApimWafFabric.signalFor(result, defaults).get.detail.get
    assertEquals(detail.count(_ == ','), 4, "at most five rules are named")
    assert(!detail.contains("7"))
  }

  test("an event with no rule id still produces a signal") {
    val result = EngineResult(Disposition.Continue, List(MatchEvent(None, Some("m"), List.empty, 2, "raw")))
    val signal = CloudApimWafFabric.signalFor(result, defaults)
    assert(signal.isDefined)
    assert(!signal.get.detail.get.contains("(rules"))
  }

  private lazy val crs =
    SecLang
      .factory(Map("crs" -> EmbeddedCRSPreset.embedded), SecLangEngineConfig.default, DefaultNoCacheSecLangIntegration.default)
      .engine(List("@import_preset crs", "SecRuleEngine On"))

  private def get(uri: String, query: (String, String)*) = crs.evaluate(
    RequestContext(
      method = "GET",
      uri = uri,
      headers = Headers(
        Map(
          "Host"       -> List("api.oto.tools"),
          "User-Agent" -> List("Mozilla/5.0 (X11; Linux x86_64)"),
          "Accept"     -> List("application/json")
        )
      ),
      query = query.map { case (k, v) => k -> List(v) }.toMap
    ),
    List(1, 2, 5)
  )

  test("the core rule set reports its own machinery on a clean request, and that is not a match") {
    val result = get("/books?page=1", "page" -> "1")
    assert(result.events.exists(_.ruleId.contains(901100)), "the setup rules are expected in the events")
    assertEquals(CloudApimWafFabric.signalFor(result, defaults), None)
  }

  test("an injection is described by the rules that detected it") {
    val result = get("/books?id=1", "id" -> "1' OR '1'='1' UNION SELECT password FROM users --")
    val signal = CloudApimWafFabric.signalFor(result, defaults).get
    assertEquals(signal.tag, "waf:blocked")
    val rules  = signal.detail.get.split("rules ")(1).stripSuffix(")").split(", ").map(_.toInt).toSeq
    assert(rules.contains(942100), signal.detail.get)
    assert(rules.forall(_ / 1000 == 942), signal.detail.get)
  }

  test("the anomaly score is not a detection, and neither is a rule with no message") {
    val scoring = MatchEvent(Some(949110), Some("Inbound Anomaly Score Exceeded"), List.empty, 2, "raw")
    val silent  = MatchEvent(Some(1000), None, List.empty, 2, "raw")
    val dashes  = MatchEvent(Some(1001), Some("--"), List.empty, 2, "raw")
    assertEquals(CloudApimWafFabric.signalFor(EngineResult(Disposition.Continue, List(scoring, silent, dashes)), defaults), None)
  }

  test("a block by a rule with no message still contributes, and names that rule") {
    val silent = MatchEvent(Some(1000), None, List.empty, 2, "raw")
    val signal = CloudApimWafFabric.signalFor(EngineResult(Disposition.Block(403, None, Some(1000)), List(silent)), defaults).get
    assertEquals(signal.tag, "waf:blocked")
    assert(signal.detail.get.endsWith("(rules 1000)"), signal.detail.get)
  }
}
