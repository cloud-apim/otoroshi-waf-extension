package com.cloud.apim.otoroshi.extensions.waf.reputation

/** What a status and an error say of the url of a list, that holds the key of whoever pays for it. */
class SourceUrlSuite extends munit.FunSuite {

  test("a url is shown without its credentials and its query string") {
    assertEquals(SourceUrl.redact("https://lists.example/drop.txt"), "https://lists.example/drop.txt")
    assertEquals(SourceUrl.redact("https://lists.example/drop.txt?key=k3y&x=1"), "https://lists.example/drop.txt?…")
    assertEquals(SourceUrl.redact("https://me:pa55@lists.example:8443/a@b/drop.txt#k3y"), "https://lists.example:8443/a@b/drop.txt#…")
    assertEquals(SourceUrl.redact("/list.txt"), "/list.txt")
    assertEquals(SourceUrl.redact(""), "")
  }

  test("the url of an entity is shown as it is stored, and one that is not known only by where it goes") {
    val called = "https://lists.example:8443/k3y/drop.txt"
    assertEquals(SourceUrl.shown(Some("https://lists.example:8443/${vault://local/k}/drop.txt"), called), "https://lists.example:8443/${vault://local/k}/drop.txt")
    assertEquals(SourceUrl.shown(None, called), "https://lists.example:8443/…")
  }

  test("an error does not repeat the url that was called, whole or in part") {
    val url = "https://me:pa55@lists.example/k3y/drop list.txt?token=t0ken&v=1"
    Seq(
      s"Illegal character in path at index 38: $url",
      "feed responded with 404: Cannot GET /k3y/drop list.txt?token=t0ken&v=1",
      "feed responded with 404: Cannot GET /k3y/drop list.txt",
      "feed responded with 403: t0ken is not a valid token",
      "could not follow https://other.example/x?token=t0ken&signature=s1gn"
    ).foreach { error =>
      val shown = SourceUrl.scrub(error, url)
      Seq("pa55", "k3y", "t0ken", "s1gn").foreach(secret => assert(!shown.contains(secret), shown))
    }
    assertEquals(SourceUrl.scrub("connection refused: lists.example/10.0.0.1:443", url), "connection refused: lists.example/10.0.0.1:443")
    assertEquals(SourceUrl.scrub("invalid $1 payload", ""), "invalid $1 payload")
  }
}
