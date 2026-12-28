package com.cloud.apim.otoroshi.extensions.waf.api

import play.api.libs.json.Json

/**
 * API-1 without a gateway: an OpenAPI 3.0 contract in YAML and a 3.1 one in JSON, compiled, and
 * what each says about requests and responses.
 */
class ContractSuite extends munit.FunSuite {

  private val petstore30 =
    """openapi: 3.0.3
      |info: { title: pets, version: "1" }
      |servers:
      |  - url: https://api.example.com/v1
      |paths:
      |  /pets:
      |    get:
      |      operationId: listPets
      |      parameters:
      |        - name: limit
      |          in: query
      |          schema: { type: integer, minimum: 1, maximum: 100 }
      |        - name: status
      |          in: query
      |          schema: { type: string, enum: [available, sold] }
      |        - name: tags
      |          in: query
      |          schema: { type: array, items: { type: string } }
      |      responses:
      |        "200":
      |          description: ok
      |          content:
      |            application/json:
      |              schema: { type: array, items: { $ref: "#/components/schemas/Pet" } }
      |    post:
      |      operationId: createPet
      |      parameters:
      |        - name: X-Request-Id
      |          in: header
      |          required: true
      |          schema: { type: string, format: uuid }
      |      requestBody:
      |        required: true
      |        content:
      |          application/json:
      |            schema: { $ref: "#/components/schemas/NewPet" }
      |      responses:
      |        "201": { description: created }
      |        4XX: { description: refused }
      |  /pets/mine:
      |    get:
      |      responses:
      |        "200": { description: ok }
      |  /pets/{petId}:
      |    parameters:
      |      - name: petId
      |        in: path
      |        required: true
      |        schema: { type: integer, format: int64 }
      |    get:
      |      responses:
      |        "200": { description: ok }
      |    delete:
      |      responses:
      |        default: { description: anything }
      |components:
      |  schemas:
      |    NewPet:
      |      type: object
      |      additionalProperties: false
      |      required: [name]
      |      properties:
      |        name: { type: string, minLength: 1 }
      |        tag: { type: string, nullable: true }
      |        born: { type: string, format: date }
      |    Pet:
      |      type: object
      |      required: [id, name]
      |      properties:
      |        id: { type: integer }
      |        name: { $ref: "#/components/schemas/Name" }
      |    Name: { type: string, minLength: 1 }
      |""".stripMargin

  private lazy val contract = ContractCompiler.compile(petstore30).fold(e => fail(e), identity)

  private def resolve(method: String, path: String) = contract.resolve(method, path)
  private def op(method: String, path: String)      = resolve(method, path).toOption.flatten.get

  test("a YAML 3.0 contract compiles, with the server's path as its base") {
    assertEquals(contract.version, "3.0.3")
    assertEquals(contract.basePath, "/v1")
    assertEquals(contract.operations.map(o => s"${o.method} ${o.path}").sorted, Seq("DELETE /pets/{petId}", "GET /pets", "GET /pets/mine", "GET /pets/{petId}", "POST /pets"))
    assertEquals(contract.warnings, Seq.empty[String])
  }

  test("a path outside the contract, or a method it does not declare, is told apart") {
    assertEquals(resolve("GET", "/v1/owners").left.map(_.kind), Left("unknown_path"))
    assertEquals(resolve("GET", "/pets").left.map(_.kind), Left("unknown_path"), "outside the base path")
    assertEquals(resolve("PUT", "/v1/pets").left.map(v => (v.kind, v.status)), Left(("method_not_allowed", 405)))
    assertEquals(contract.allowed("/v1/pets/12").sorted, Seq("DELETE", "GET"))
    assertEquals(resolve("OPTIONS", "/v1/pets"), Right(None), "a preflight is the browser asking")
    assertEquals(op("HEAD", "/v1/pets").operation.operationId, Some("listPets"), "a HEAD is a GET without its body")
    assertEquals(op("GET", "/v1/pets/").operation.path, "/pets")
  }

  test("a literal path wins over a template, and path parameters are decoded and typed") {
    assertEquals(op("GET", "/v1/pets/mine").operation.path, "/pets/mine")
    val m = op("GET", "/v1/pets/42")
    assertEquals(m.params, Map("petId" -> "42"))
    assertEquals(contract.checkParameters(m, Map.empty, Map.empty, false), Seq.empty)
    val bad = op("GET", "/v1/pets/forty%20two")
    assertEquals(bad.params, Map("petId" -> "forty two"))
    assertEquals(contract.checkParameters(bad, Map.empty, Map.empty, false).map(_.kind), Seq("invalid_parameter"))
  }

  test("query parameters are read as their schema says: numbers, enums, arrays") {
    val m = op("GET", "/v1/pets")
    def check(query: Map[String, Seq[String]], unknown: Boolean = false) = contract.checkParameters(m, query, Map.empty, unknown).map(v => (v.kind, v.where))
    assertEquals(check(Map("limit" -> Seq("10"), "status" -> Seq("sold"), "tags" -> Seq("a", "b"))), Seq.empty)
    assertEquals(check(Map("limit" -> Seq("1000"))), Seq(("invalid_parameter", "query limit")))
    assertEquals(check(Map("limit" -> Seq("ten"))), Seq(("invalid_parameter", "query limit")))
    assertEquals(check(Map("status" -> Seq("lost"))), Seq(("invalid_parameter", "query status")))
    assertEquals(check(Map("debug" -> Seq("1"))), Seq.empty, "unknown parameters are let through unless asked")
    assertEquals(check(Map("debug" -> Seq("1")), unknown = true), Seq(("unknown_parameter", "query debug")))
  }

  private def compile(servers: String = "", paths: String, components: String = "", basePath: String = ""): CompiledContract =
    ContractCompiler.compile(s"""{"openapi":"3.0.3","info":{"title":"t","version":"1"}$servers,"paths":{$paths}$components}""", basePath).fold(e => fail(e), identity)

  private def get(parameters: String*): String = s"""{"get":{"parameters":[${parameters.mkString(",")}],"responses":{"200":{"description":"ok"}}}}"""

  test("a path parameter can be a part of its segment, and the more literal path wins") {
    def path(name: String) = s"""{"name":"$name","in":"path","required":true,"schema":{"type":"string","maxLength":8}}"""
    val c = compile(paths =
      s""""/files/{name}.json":${get(path("name"))},"/files/{id}":${get(path("id"))},"/files/all.json":${get()},"/diff/{from}...{to}":${get(path("from"), path("to"))}"""
    )
    def matched(p: String) = c.resolve("GET", p).toOption.flatten.map(m => (m.operation.path, m.params))
    assertEquals(matched("/files/report.json"), Some(("/files/{name}.json", Map("name" -> "report"))))
    assertEquals(matched("/files/my%20report.json"), Some(("/files/{name}.json", Map("name" -> "my report"))))
    assertEquals(matched("/files/a.json.json"), Some(("/files/{name}.json", Map("name" -> "a.json"))))
    assertEquals(matched("/files/all.json"), Some(("/files/all.json", Map.empty[String, String])))
    assertEquals(matched("/files/42"), Some(("/files/{id}", Map("id" -> "42"))))
    assertEquals(matched("/files/.json"), Some(("/files/{id}", Map("id" -> ".json"))), "a parameter is never empty")
    assertEquals(matched("/diff/v1...v2"), Some(("/diff/{from}...{to}", Map("from" -> "v1", "to" -> "v2"))))
    assertEquals(c.resolve("GET", "/diff/v1..v2").left.map(_.kind), Left("unknown_path"))
    val m = c.resolve("GET", "/diff/v1...v2").toOption.flatten.get
    assertEquals(m.objectId, Some("v1/v2"))
    assertEquals(c.checkParameters(m, Map.empty, Map.empty, false), Seq.empty)
    val long = c.resolve("GET", "/files/much-too-long.json").toOption.flatten.get
    assertEquals(c.checkParameters(long, Map.empty, Map.empty, false).map(v => (v.kind, v.where)), Seq(("invalid_parameter", "path name")))
    assertEquals(AuthPosture.samplePath("/v1", "/files/{name}.json"), "/v1/files/1.json")
  }

  test("the variables of a server have their default, and what they leave out is said") {
    def of(url: String, variables: String) = compile(s""","servers":[{"url":"$url","variables":{$variables}}]""", s""""/pets":${get()}""")
    val region = of("https://{region}.example.com/v1", """"region":{"default":"eu"}""")
    assertEquals((region.basePath, region.warnings), ("/v1", Seq.empty[String]))
    val base   = of("https://api.example.com/{version}", """"version":{"default":"v2","enum":["v1","v2"]}""")
    assertEquals(base.basePath, "/v2")
    assert(base.warnings.exists(_.contains("version")), s"${base.warnings}")
    val broken = of("https://api.example.com/{version}", "")
    assertEquals(broken.basePath, "")
    assert(broken.warnings.exists(_.contains("version")), s"${broken.warnings}")
    val chosen = compile(""","servers":[{"url":"https://api.example.com/{version}"}]""", s""""/pets":${get()}""", basePath = "/v3")
    assertEquals((chosen.basePath, chosen.warnings), ("/v3", Seq.empty[String]), "the servers are not used")
  }

  test("query parameters are read in the style they declare") {
    def query(name: String, schema: String, more: String = "") = s"""{"name":"$name","in":"query","schema":$schema$more}"""
    val ints    = """{"type":"array","maxItems":3,"items":{"type":"integer"}}"""
    val filter  = """{"type":"object","required":["age"],"additionalProperties":false,"properties":{"age":{"type":"integer"},"tags":{"type":"array","items":{"type":"integer"}},"in":{"type":"object"}}}"""
    val c       = compile(paths = s""""/a":${get(
        query("pipes", ints, ""","style":"pipeDelimited""""),
        query("spaces", ints, ""","style":"spaceDelimited""""),
        query("each", ints, ""","style":"pipeDelimited","explode":true"""),
        query("filter", filter, ""","style":"deepObject""""),
        query("flat", filter, ""","explode":false""")
      )},"/b":${get(query("where", filter), query("page", """{"type":"integer"}"""))},"/c":${get(query("open", """{"type":"object","additionalProperties":{"type":"integer"}}"""), query("page", """{"type":"string"}"""))}""")
    def check(path: String)(values: (String, Seq[String])*) =
      c.checkParameters(c.resolve("GET", path).toOption.flatten.get, values.toMap, Map.empty, true).map(v => (v.kind, v.where))
    assertEquals(check("/a")("pipes" -> Seq("1|2|3"), "spaces" -> Seq("1 2 3"), "each" -> Seq("1", "2")), Seq.empty)
    assertEquals(check("/a")("pipes" -> Seq("1|x")), Seq(("invalid_parameter", "query pipes")))
    assertEquals(check("/a")("spaces" -> Seq("1 2 3 4")), Seq(("invalid_parameter", "query spaces")))
    assertEquals(check("/a")("filter[age]" -> Seq("10"), "filter[tags]" -> Seq("1", "2")), Seq.empty)
    assertEquals(check("/a")("filter[age]" -> Seq("ten")), Seq(("invalid_parameter", "query filter")))
    assertEquals(check("/a")("filter[admin]" -> Seq("1"), "filter[age]" -> Seq("10")), Seq(("invalid_parameter", "query filter")))
    assertEquals(check("/a")("filter[in][deep]" -> Seq("1")), Seq.empty, "nothing says how a nested object is written")
    assertEquals(check("/a")("filters[age]" -> Seq("10")), Seq(("unknown_parameter", "query filters[age]")))
    assertEquals(check("/a")("flat" -> Seq("age,10")), Seq.empty)
    assertEquals(check("/a")("flat" -> Seq("age,ten")), Seq(("invalid_parameter", "query flat")))
    // the default of an object: each of its properties is a parameter
    assertEquals(check("/b")("age" -> Seq("10"), "page" -> Seq("2")), Seq.empty)
    assertEquals(check("/b")("age" -> Seq("ten")), Seq(("invalid_parameter", "query where")))
    assertEquals(check("/b")("debug" -> Seq("1")), Seq(("unknown_parameter", "query debug")))
    assertEquals(check("/b")(), Seq.empty, "it is not required")
    assertEquals(check("/c")("anything" -> Seq("1"), "page" -> Seq("two")), Seq.empty)
    assertEquals(check("/c")("anything" -> Seq("one")), Seq(("invalid_parameter", "query open")))
  }

  test("a required object is written as nothing when it is empty, which its schema judges") {
    def of(style: String, required: String) = compile(paths =
      s""""/a":${get(s"""{"name":"page","in":"query","required":true,"style":"$style","schema":{"type":"object","required":[$required],"properties":{"size":{"type":"integer"}}}}""")}"""
    )
    Seq("form", "deepObject").foreach { style =>
      def check(c: CompiledContract) = c.checkParameters(c.resolve("GET", "/a").toOption.flatten.get, Map.empty, Map.empty, true).map(_.where)
      assertEquals(check(of(style, "")), Seq.empty, style)
      assertEquals(check(of(style, """"size"""")), Seq("query page"), style)
    }
  }

  test("a list of a path or of a header is separated by commas, exploded or not") {
    val ints = """{"type":"array","items":{"type":"integer"}}"""
    val c    = compile(paths = s""""/a/{ids}":${get(
        s"""{"name":"ids","in":"path","required":true,"explode":true,"schema":$ints}""",
        s"""{"name":"X-Ids","in":"header","explode":true,"schema":$ints}""",
        """{"name":"X-Point","in":"header","explode":true,"schema":{"type":"object","properties":{"x":{"type":"integer"}}}}"""
      )}""")
    def check(path: String, headers: (String, String)*) =
      c.checkParameters(c.resolve("GET", path).toOption.flatten.get, Map.empty, headers.groupMap(_._1)(_._2), true).map(v => (v.kind, v.where))
    assertEquals(check("/a/1,2,3", "x-ids" -> "1, 2", "x-point" -> "x=1,y=2"), Seq.empty)
    assertEquals(check("/a/1", "x-ids" -> "1", "x-ids" -> "2, 3"), Seq.empty, "a list can be written on several lines")
    assertEquals(check("/a/1", "x-ids" -> "1", "x-ids" -> "b"), Seq(("invalid_parameter", "header X-Ids")))
    assertEquals(check("/a/1", "x-point" -> "x=1", "x-point" -> "x=2"), Seq(("invalid_parameter", "header X-Point")))
    assertEquals(check("/a/1,b", "x-ids" -> "1, b", "x-point" -> "x=a"), Seq(("invalid_parameter", "path ids"), ("invalid_parameter", "header X-Ids"), ("invalid_parameter", "header X-Point")))
  }

  test("a cookie is checked as it reads once decoded, and an exploded list in one is left alone") {
    val c = compile(paths = s""""/a":${get(
        """{"name":"plan","in":"cookie","required":true,"schema":{"type":"string","enum":["pay as you go","free"]}}""",
        """{"name":"ids","in":"cookie","schema":{"type":"array","items":{"type":"integer"}}}"""
      )}""")
    def check(cookies: (String, String)*) =
      c.checkParameters(c.resolve("GET", "/a").toOption.flatten.get, Map.empty, Map.empty, true, cookies.groupMap(_._1)(_._2)).map(v => (v.kind, v.where))
    assertEquals(check("plan" -> "pay%20as%20you%20go", "ids" -> "a", "theme" -> "dark"), Seq.empty)
    assertEquals(check("plan" -> "gold"), Seq(("invalid_parameter", "cookie plan")))
    assertEquals(check("plan" -> "free", "plan" -> "free"), Seq.empty, "a browser sends the cookies of two paths")
    assertEquals(check("plan" -> "free", "plan" -> "gold"), Seq(("invalid_parameter", "cookie plan")))
    assertEquals(check(), Seq(("missing_parameter", "cookie plan")))
  }

  test("a parameter that is not a list is given once") {
    val filter = """{"type":"object","properties":{"age":{"type":"integer"},"tags":{"type":"array","items":{"type":"integer"}}}}"""
    val c      = compile(paths = s""""/a":${get(
        """{"name":"limit","in":"query","schema":{"type":"integer","maximum":100}}""",
        """{"name":"ids","in":"query","schema":{"type":"array","items":{"type":"integer"}}}""",
        """{"name":"flat","in":"query","explode":false,"schema":{"type":"array","items":{"type":"integer"}}}""",
        s"""{"name":"filter","in":"query","style":"deepObject","schema":$filter}""",
        """{"name":"plan","in":"query","schema":{"enum":["free","gold"]}}""",
        """{"name":"note","in":"query","schema":{}}"""
      )},"/b":${get(s"""{"name":"where","in":"query","schema":$filter}""")}""")
    def check(path: String)(values: (String, Seq[String])*) =
      c.checkParameters(c.resolve("GET", path).toOption.flatten.get, values.toMap, Map.empty, true).map(v => (v.where, v.detail))
    assertEquals(check("/a")("limit" -> Seq("1", "100000")), Seq(("query limit", "given 2 times, it has one value")))
    assertEquals(check("/a")("ids" -> Seq("1", "2"), "filter[age]" -> Seq("1"), "filter[tags]" -> Seq("1", "2"), "note" -> Seq("a", "b")), Seq.empty)
    assertEquals(check("/a")("flat" -> Seq("1,2", "x")), Seq(("query flat", "given 2 times, it has one value")))
    assertEquals(check("/a")("filter[age]" -> Seq("1", "x")), Seq(("query filter", "given 2 times, it has one value")))
    assertEquals(check("/a")("plan" -> Seq("free", "admin")).map(_._1), Seq("query plan"), "no type, and yet not a list")
    assertEquals(check("/b")("age" -> Seq("1", "x")), Seq(("query where", "given 2 times, it has one value")))
  }

  test("a path that climbs is outside the contract, however it is written") {
    Seq("..", ".", "%2e%2e", "%2E.", "%252e%252e", "..;a=b", "x%2f..%2fadmin", "x%5c..%5cadmin").foreach { segment =>
      assertEquals(resolve("DELETE", s"/v1/pets/$segment").left.map(v => (v.kind, v.status)), Left(("unknown_path", 404)), segment)
    }
    assertEquals(resolve("GET", "/v1/pets/%2e%2e/pets").left.map(_.kind), Left("unknown_path"))
    Seq("...", "a..b", ".well-known", "rex%2Fmax").foreach(name => assertEquals(op("GET", s"/v1/pets/$name").operation.path, "/pets/{petId}", name))
  }

  test("a document that a recursive schema can be tried on in too many ways is not tried for long") {
    val node    = """{"oneOf":[{"$ref":"#/components/schemas/And"},{"$ref":"#/components/schemas/Or"},{"$ref":"#/components/schemas/Not"}]}"""
    def of(k: String) = s"""{"type":"object","required":["kind","of"],"properties":{"kind":{"enum":["$k"]},"of":{"$$ref":"#/components/schemas/Node"}}}"""
    val leaf    = """{"type":"object","required":["field"],"additionalProperties":false,"properties":{"field":{"type":"string"}}}"""
    val c       = compile(
      paths = """"/search":{"post":{"requestBody":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Node"}}}},"responses":{}}}""",
      components = s""","components":{"schemas":{"Node":${node.dropRight(2)},{"$$ref":"#/components/schemas/Leaf"}]},"And":${of("and")},"Or":${of("or")},"Not":${of("not")},"Leaf":$leaf}}"""
    )
    val media   = c.bodyMedia(c.resolve("POST", "/search").toOption.flatten.get, Some("application/json"), hasBody = true).toOption.flatten.get
    def nested(levels: Int, last: String) = """{"kind":"and","of":""" * levels + last + "}" * levels
    assertEquals(c.checkBody(media, nested(4, """{"field":"a"}""")), Seq.empty, "a filter anybody writes")
    val wrong   = c.checkBody(media, nested(3, """{"field":1}"""))
    assert(wrong.nonEmpty && wrong.size <= 5, s"$wrong")
    val started = System.nanoTime()
    (1 to 5).foreach(_ => assertEquals(c.checkBody(media, nested(40, "1")).map(v => (v.kind, v.detail)), Seq(("invalid_body", "too many ways to match its schema, it cannot be checked"))))
    val each    = (System.nanoTime() - started) / 5000000L
    assert(each < 5000L, s"$each ms each")
  }

  test("a large document is checked whole, and one nested too deep is not") {
    val c     = compile(paths = """"/a":{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"array","items":{"type":"object","required":["id","tags"],"properties":{"id":{"type":"integer","minimum":1},"name":{"type":"string","maxLength":20},"tags":{"type":"array","items":{"anyOf":[{"type":"integer"},{"type":"boolean"},{"type":"string","pattern":"^[a-z]+$"}]}}}}}}}},"responses":{}}}""")
    val media = c.bodyMedia(c.resolve("POST", "/a").toOption.flatten.get, Some("application/json"), hasBody = true).toOption.flatten.get
    val items = (1 to 20000).map(i => s"""{"id":$i,"name":"n$i","tags":["a","b",$i,true]}""")
    assertEquals(c.checkBody(media, items.mkString("[", ",", "]")), Seq.empty)
    assertEquals(c.checkBody(media, (items :+ """{"id":0,"tags":[]}""").mkString("[", ",", "]")).size, 1, "the last one is wrong")
    assertEquals(c.checkBody(media, items.map(_ => "1").mkString("[", ",", "]")).size, 5, "no more is told than what a person reads")
    assertEquals(c.checkBody(media, "[" * 5000 + "]" * 5000).map(_.detail), Seq("nested more than 128 levels deep, it cannot be checked"))
    assert(!BoundedValidation.deeperThan("[" * 128 + "]" * 128, 128))
    assert(!BoundedValidation.deeperThan("[\"" + "[{\\\"" * 500 + "\"]", 128), "what is in a text opens nothing")
  }

  test("a style that is not read accuses nobody, and is a warning") {
    val c = compile(paths = s""""/a/{id}":${get(
        """{"name":"id","in":"path","required":true,"style":"matrix","schema":{"type":"integer"}}""",
        """{"name":"where","in":"query","content":{"application/json":{"schema":{"type":"object"}}}}"""
      )}""")
    val m = c.resolve("GET", "/a/;id=4").toOption.flatten.get
    assertEquals(c.checkParameters(m, Map("where" -> Seq("{}")), Map.empty, true), Seq.empty)
    assert(c.warnings.exists(_.contains("path id")), s"${c.warnings}")
    assert(c.warnings.exists(_.contains("query where")), s"${c.warnings}")
  }

  test("an apikey the contract asks for in the query is a declared parameter") {
    val schemes = ""","components":{"securitySchemes":{"key":{"type":"apiKey","in":"query","name":"api_key"},"other":{"type":"apiKey","in":"header","name":"X-Key"}}}"""
    def secured(security: String) = s"""{"get":{$security"responses":{"200":{"description":"ok"}}}}"""
    val c       = compile(paths = s""""/a":${secured(""""security":[{"key":[]},{"other":[]}],""")},"/b":${secured(""""security":[{"other":[]}],""")},"/c":${secured("")}""", components = schemes)
    def check(path: String, name: String) =
      c.checkParameters(c.resolve("GET", path).toOption.flatten.get, Map(name -> Seq("secret")), Map.empty, true).map(_.kind)
    assertEquals(check("/a", "api_key"), Seq.empty)
    assertEquals(check("/a", "X-Key"), Seq("unknown_parameter"))
    assertEquals(check("/b", "api_key"), Seq("unknown_parameter"), "this operation does not take it")
    assertEquals(check("/c", "api_key"), Seq.empty, "the contract does not say which operations take it")
  }

  test("a required header is required, and its format asserted") {
    val m = op("POST", "/v1/pets")
    assertEquals(contract.checkParameters(m, Map.empty, Map.empty, false).map(_.kind), Seq("missing_parameter"))
    assertEquals(contract.checkParameters(m, Map.empty, Map("x-request-id" -> Seq("nope")), false).map(_.kind), Seq("invalid_parameter"))
    assertEquals(contract.checkParameters(m, Map.empty, Map("x-request-id" -> Seq("3f2b8c1e-9a4d-4e2f-8b1a-0c9d8e7f6a5b")), false), Seq.empty)
  }

  test("a body is required, of a declared media type, and matching its schema through references") {
    val m = op("POST", "/v1/pets")
    assertEquals(contract.bodyMedia(m, None, hasBody = false).left.map(_.kind), Left("missing_body"))
    assertEquals(contract.bodyMedia(m, Some("text/plain"), hasBody = true).left.map(v => (v.kind, v.status)), Left(("unsupported_media_type", 415)))
    val media = contract.bodyMedia(m, Some("application/json; charset=utf-8"), hasBody = true).toOption.flatten.get
    assertEquals(contract.checkBody(media, """{"name":"rex","tag":null,"born":"2020-02-03"}"""), Seq.empty, "nullable, a date")
    def kinds(json: String) = contract.checkBody(media, json).map(_.kind)
    assertEquals(kinds("""{"tag":"x"}"""), Seq("invalid_body"), "name is required")
    assertEquals(kinds("""{"name":"rex","admin":true}"""), Seq("invalid_body"), "additionalProperties: false")
    assertEquals(kinds("""{"name":"rex","born":"yesterday"}"""), Seq("invalid_body"), "formats are asserted")
    assertEquals(kinds("""{"name":"""), Seq("invalid_body"), "not JSON")
    assert(contract.checkBody(media, """{"tag":"x"}""").head.detail.contains("name"), contract.checkBody(media, """{"tag":"x"}""").toString)
  }

  test("a response is checked against its status, its class, then default") {
    val list = op("GET", "/v1/pets")
    val media = contract.responseMedia(list, 200, Some("application/json"), hasBody = true).toOption.flatten.get
    assertEquals(contract.checkResponseBody(list, 200, media, """[{"id":1,"name":"rex"}]"""), Seq.empty)
    assertEquals(contract.checkResponseBody(list, 200, media, """[{"name":"rex"}]""").map(_.kind), Seq("invalid_response"))
    assert(contract.checkResponseBody(list, 200, media, """[{"name":"rex"}]""").head.detail.contains("required property 'id'"), "in English")
    assertEquals(contract.responseMedia(list, 500, None, hasBody = false).left.map(_.kind), Left("undeclared_status"))
    assertEquals(contract.responseMedia(list, 200, Some("text/html"), hasBody = true).left.map(_.kind), Left("undeclared_media_type"))
    assertEquals(contract.responseMedia(op("POST", "/v1/pets"), 422, None, hasBody = true), Right(None), "4XX")
    assertEquals(contract.responseMedia(op("DELETE", "/v1/pets/1"), 503, None, hasBody = true), Right(None), "default")
  }

  test("a 3.1 contract in JSON reads its types as JSON Schema 2020-12 does") {
    val spec = Json.obj(
      "openapi" -> "3.1.0",
      "info"    -> Json.obj("title" -> "t", "version" -> "1"),
      "paths"   -> Json.obj(
        "/items/{id}" -> Json.obj(
          "put" -> Json.obj(
            "parameters"  -> Json.arr(Json.obj("name" -> "id", "in" -> "path", "required" -> true, "schema" -> Json.obj("type" -> "string", "pattern" -> "^[a-z]+$"))),
            "requestBody" -> Json.obj(
              "content" -> Json.obj("application/merge-patch+json" -> Json.obj("schema" -> Json.obj("type" -> "object", "properties" -> Json.obj("note" -> Json.obj("type" -> Json.arr("string", "null"))))))
            ),
            "responses"   -> Json.obj("204" -> Json.obj("description" -> "done"))
          )
        )
      )
    )
    val c     = ContractCompiler.compile(Json.stringify(spec)).fold(e => fail(e), identity)
    assertEquals(c.basePath, "")
    val m     = c.resolve("PUT", "/items/abc").toOption.flatten.get
    assertEquals(c.checkParameters(m, Map.empty, Map.empty, false), Seq.empty)
    assertEquals(c.checkParameters(c.resolve("PUT", "/items/ABC").toOption.flatten.get, Map.empty, Map.empty, false).map(_.kind), Seq("invalid_parameter"))
    val media = c.bodyMedia(m, Some("application/merge-patch+json"), hasBody = true).toOption.flatten.get
    assertEquals(c.checkBody(media, """{"note":null}"""), Seq.empty)
    assertEquals(c.checkBody(media, """{"note":3}""").map(_.kind), Seq("invalid_body"))
    assertEquals(c.bodyMedia(m, Some("application/json"), hasBody = false), Right(None), "an optional body")
  }

  test("what is not an OpenAPI 3 contract says why, and a reference out of the document is a warning") {
    assertEquals(ContractCompiler.compile("").left.toOption.isDefined, true)
    assert(ContractCompiler.compile("""{"swagger":"2.0"}""").left.exists(_.contains("Swagger 2")))
    assert(ContractCompiler.compile("""{"openapi":"2.5"}""").left.exists(_.contains("not supported")))
    assert(ContractCompiler.compile("openapi: [unclosed").isLeft)
    val c = ContractCompiler.compile(
      """{"openapi":"3.0.0","paths":{"/a":{"post":{"requestBody":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Missing"}}}},"responses":{}}}}}""",
      basePath = "api/"
    ).fold(e => fail(e), identity)
    assertEquals(c.basePath, "/api")
    assert(c.warnings.exists(_.contains("Missing")), s"${c.warnings}")
    val m = c.resolve("POST", "/api/a").toOption.flatten.get
    assertEquals(c.bodyMedia(m, Some("application/json"), hasBody = true).map(_.map(media => c.checkBody(media, "{}"))), Right(Some(Seq.empty)), "a schema that cannot run checks nothing")
  }
}
