package com.cloud.apim.otoroshi.extensions.waf.body

import com.cloud.apim.seclang.model.{ByteString, Headers, RequestContext}

class ParsedBodySuite extends munit.FunSuite {

  private val mark = "\uFEFF"

  private def context(contentType: String, body: String): RequestContext =
    RequestContext(method = "POST", uri = "/", headers = Headers(Map("Content-Type" -> List(contentType))), body = Some(ByteString(body)))

  private def unread(contentType: String, body: String, truncated: Boolean = false): Boolean =
    ParsedBody.unread(ParsedBody.withoutMark(context(contentType, body)), truncated)

  private val json = "application/json; charset=utf-8"

  test("a json document the engine parses is read") {
    Seq("""{"a":"b"}""", """ [{"a":1}] """, "null", "12", "\"text\"", """{"a":{"b":[1,2]}}""" + "\n").foreach { body =>
      assert(!unread(json, body), body)
      assert(!unread("application/vnd.api+json", body), body)
    }
  }

  test("what other parsers read and the engine does not is not") {
    Seq(
      """{'a':'b'}""",
      """{a:"b"}""",
      """{"a":"b",}""",
      """/* c */ {"a":"b"}""",
      """{"a":"b" // c""" + "\n}",
      """{"a":NaN}""",
      """{"a":1e99999999,"b":"c"}""",
      """{"a":"b"""",
      "a=b"
    ).foreach(body => assert(unread(json, body), body))
  }

  test("a second document after the first is in no field") {
    Seq("""{"a":1}{"b":2}""", """{"a":1}""" + "\n" + """{"b":2}""", "1 2", "{} x").foreach(body => assert(unread(json, body), body))
  }

  test("nothing is hidden in a body with nothing in it, nor in one the engine reads as text") {
    assert(!unread(json, ""))
    assert(!unread(json, " \r\n"))
    assert(!ParsedBody.unread(context(json, "").copy(body = None), truncated = false))
    assert(!unread("text/plain", "{"))
    assert(!unread("application/x-www-form-urlencoded", "%zz&=&a"))
  }

  test("a document cut at the limit does not have to parse") {
    assert(!unread(json, """{"a":"b""", truncated = true))
    assert(!unread("application/xml", "<a><b>", truncated = true))
    assert(!unread("multipart/form-data; boundary=b", "preamble", truncated = true))
  }

  test("a byte order mark is skipped, and the document after it read") {
    val ctx = ParsedBody.withoutMark(context(json, mark + """{"a":"b"}"""))
    assertEquals(ctx.args, Map("a" -> List("b")))
    assert(!unread(json, mark + """{"a":"b"}"""))
    assert(!unread("text/xml", mark + "<a>b</a>"))
    assert(unread(json, mark + mark + """{"a":"b"}"""))
    val text = context("text/plain", mark + "a")
    assertEquals(ParsedBody.withoutMark(text), text)
  }

  test("an xml that does not parse is not read") {
    assert(!unread("application/xml", """<?xml version="1.0"?><a b="c">d</a>"""))
    assert(unread("application/xml", "<a>b"))
    assert(unread("text/xml", "a=b"))
  }

  private def form(boundary: String): String =
    s"--$boundary\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\nb\r\n--$boundary--\r\n"

  test("a multipart body is read with the one boundary it has") {
    Seq(
      "multipart/form-data; boundary=abc",
      "multipart/form-data; boundary=\"abc\"",
      "Multipart/Form-Data; charset=utf-8; Boundary=abc",
      "multipart/form-data; boundary=abc; charset=utf-8",
      "multipart/form-data; boundary=abc; boundary=abc"
    ).foreach(ct => assert(!unread(ct, form("abc")), ct))
    assert(!unread("multipart/form-data; boundary=abc", "preamble\r\n" + form("abc")))
  }

  test("a multipart body whose boundary is missing, or can be read as another one, is not") {
    Seq(
      "multipart/form-data",
      "multipart/form-data; boundary=",
      "multipart/form-data; boundary=abc; boundary=def",
      "multipart/form-data; boundary=def; boundary=abc",
      "multipart/form-data; boundary*=utf-8''def; boundary=abc",
      "multipart/form-data; boundary=abc; boundary*0=d; boundary*1=ef",
      "multipart/form-data; boundary=\"abc; boundary=def\"",
      "multipart/form-data; x-boundary=abc; boundary=def",
      "multipart/form-data; boundary =abc"
    ).foreach { ct =>
      assert(unread(ct, form("abc")), ct)
      // the head of the body is enough to tell
      assert(unread(ct, form("abc"), truncated = true), ct)
    }
    assert(unread("multipart/form-data; boundary=def", form("abc")))
  }
}
