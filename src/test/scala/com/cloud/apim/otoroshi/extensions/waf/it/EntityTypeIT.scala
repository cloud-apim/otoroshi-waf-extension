package com.cloud.apim.otoroshi.extensions.waf.it

import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.CloudApimWafExtension
import play.api.libs.json.*
import play.api.libs.ws.WSBodyWritables.writeableOf_String

import scala.concurrent.Await
import scala.concurrent.duration.*

/**
 * The admin api of Otoroshi writes the kind of an entity in a top level `kind` of what it returns.
 * What a form does, reading an entity and sending it back, must leave the entity what it was.
 */
class EntityTypeIT extends munit.FunSuite {

  override val munitTimeout = Duration(5, "min")

  private def states = {
    val security = Gateway.instance.env.adminExtensions.extension[CloudApimWafExtension].get.security
    Await.result(security.syncStates(), 30.seconds)
    security.states
  }

  private def api(plural: String): String = s"/apis/waf.extensions.cloud-apim.com/v1/$plural"

  /** Creates it, then reads it and saves it as it was read, but for its name. */
  private def savedAsRead(plural: String, id: String, fields: JsObject)(check: => Unit): Unit = {
    val path = api(plural)
    try {
      val created = Gateway.post(path, Json.obj("id" -> id, "name" -> "it") ++ fields)
      assert(created.status < 300, created.body)
      check
      val read = Gateway.await(Gateway.admin(s"$path/$id").get()).json.as[JsObject]
      val put  = Gateway.await(Gateway.admin(s"$path/$id").put(Json.stringify(read ++ Json.obj("name" -> "renamed"))))
      assert(put.status < 300, put.body)
      assertEquals((Gateway.await(Gateway.admin(s"$path/$id").get()).json \ "name").as[String], "renamed")
      check
    } finally Gateway.delete(s"$path/$id")
  }

  private val vendor = Json.obj(
    "verify_url"        -> "https://vendor.example/siteverify",
    "widget_script_url" -> "https://vendor.example/widget.js",
    "secret_key"        -> "it"
  )

  Seq("type", "kind").foreach { field =>
    test(s"a scanner created with its protocol in '$field' keeps it when it is read and saved") {
      savedAsRead("malware-scanners", s"malware-scanner_$field", Json.obj(field -> "icap")) {
        val scanner = states.malwareScanner(s"malware-scanner_$field").get
        assertEquals((scanner.kind, scanner.port), ("icap", 1344))
      }
    }

    test(s"a challenge provider created with its type in '$field' keeps it when it is read and saved") {
      savedAsRead("challenge-providers", s"challenge-provider_pow_$field", Json.obj(field -> "pow")) {
        val provider = states.challengeProvider(s"challenge-provider_pow_$field").get
        assertEquals((provider.kind, provider.usable), ("pow", true))
      }
      savedAsRead("challenge-providers", s"challenge-provider_vendor_$field", vendor ++ Json.obj(field -> "vendor")) {
        val provider = states.challengeProvider(s"challenge-provider_vendor_$field").get
        assertEquals((provider.kind, provider.usable), ("vendor", true))
      }
    }
  }
}
