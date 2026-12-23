package com.cloud.apim.otoroshi.extensions.waf.entities

import play.api.libs.json.*

/**
 * The type of a scanner and of a challenge provider: written in `type`, read from `kind` too, where
 * it was stored before and where the admin api of Otoroshi leaves the kind of the entity.
 */
class EntityTypeSuite extends munit.FunSuite {

  private def scanner(fields: (String, Json.JsValueWrapper)*): MalwareScanner =
    MalwareScanner.format.reads(Json.obj("id" -> "s", "name" -> "s") ++ Json.obj(fields*)).get

  private def provider(fields: (String, Json.JsValueWrapper)*): ChallengeProvider =
    ChallengeProvider.format.reads(Json.obj("id" -> "p", "name" -> "p") ++ Json.obj(fields*)).get

  private val scannerKind  = "waf.extensions.cloud-apim.com/MalwareScanner"
  private val providerKind = "waf.extensions.cloud-apim.com/ChallengeProvider"

  test("the type is written in 'type' only") {
    Seq(scanner("type" -> "icap").json, provider("type" -> "vendor").json).foreach { json =>
      assert((json \ "kind").isEmpty, json)
    }
    assertEquals((scanner("type" -> "icap").json \ "type").as[String], "icap")
    assertEquals((provider("type" -> "vendor").json \ "type").as[String], "vendor")
  }

  test("what was stored before 'type' keeps its type") {
    assertEquals((scanner("kind" -> "icap").kind, scanner("kind" -> "icap").port), ("icap", 1344))
    assertEquals(scanner("kind" -> "clamd").kind, "clamd")
    assertEquals((provider("kind" -> "pow").kind, provider("kind" -> "Vendor").kind), ("pow", "vendor"))
  }

  test("the kind the admin api writes never is the type") {
    assertEquals(scanner("type" -> "icap", "kind" -> scannerKind).kind, "icap")
    assertEquals(provider("type" -> "vendor", "kind" -> providerKind).kind, "vendor")
    assertEquals((scanner().kind, provider().kind), ("clamd", "pow"))
  }

  test("a provider the backoffice saved before 'type' is what its fields say") {
    assert(provider("kind" -> providerKind, "verify_url" -> "", "preset_ref" -> JsNull).usable)
    assertEquals(provider("kind" -> providerKind, "preset_ref" -> "captcha-eu").kind, "vendor")
    assertEquals(provider("kind" -> providerKind, "verify_url" -> "https://vendor.example/siteverify").kind, "vendor")
  }
}
