package com.cloud.apim.otoroshi.extensions.waf.feeds

import com.cloud.apim.otoroshi.extensions.waf.access.Reader
import com.cloud.apim.otoroshi.extensions.waf.entities.{RuleFeed, WafRuleset}
import com.cloud.apim.otoroshi.extensions.waf.reputation.{EnvHttpClient, HttpCall}
import com.cloud.apim.seclang.impl.engine.SecLangEngine
import org.apache.pekko.actor.Cancellable
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.next.extensions.AdminExtensionBackofficeAuthRoute
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.waf.{WafExtensionDatastores, WafExtensionState}
import play.api.{Configuration, Logger}
import play.api.libs.json.*
import play.api.mvc.{Result, Results}

import java.util.concurrent.atomic.AtomicReference
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/** One version of a feed, as it was fetched, and the packs of it that were checked. */
final case class FeedVersion(
    version: String,
    publishedAt: Long,
    fetchedAt: Long,
    signedBy: Option[String],
    raw: String,
    since: Long = 0L,
    checked: Seq[String] = Seq.empty
) {

  lazy val bundle: Option[RuleBundle] = RuleBundles.parse(raw).toOption

  def json: JsValue = Json.obj(
    "version"      -> version,
    "published_at" -> publishedAt,
    "fetched_at"   -> fetchedAt,
    "signed_by"    -> signedBy,
    "since"        -> since,
    "checked"      -> checked,
    "raw"          -> raw
  )

  /** What the console shows: everything but the bundle itself. */
  def summary: JsValue = Json.obj(
    "version"      -> version,
    "published_at" -> publishedAt,
    "fetched_at"   -> fetchedAt,
    "signed_by"    -> signedBy,
    "since"        -> since,
    "packs"        -> JsArray(bundle.toSeq.flatMap(_.packs.map(_.summary)))
  )
}

object FeedVersion {
  def read(json: JsValue): Option[FeedVersion] = Try {
    FeedVersion(
      version = (json \ "version").as[String],
      publishedAt = (json \ "published_at").asOpt[Long].getOrElse(0L),
      fetchedAt = (json \ "fetched_at").asOpt[Long].getOrElse(0L),
      signedBy = (json \ "signed_by").asOpt[String],
      raw = (json \ "raw").as[String],
      since = (json \ "since").asOpt[Long].getOrElse(0L),
      checked = (json \ "checked").asOpt[Seq[String]].getOrElse(Seq.empty)
    )
  }.toOption
}

/**
 * Where a feed stands: the version installed, the one before it, one waiting to be promoted, and
 * how the last check went.
 */
final case class FeedState(
    active: Option[FeedVersion] = None,
    previous: Option[FeedVersion] = None,
    pending: Option[FeedVersion] = None,
    // a version an operator rolled back from is not promoted again on its own
    rejected: Option[String] = None,
    // the settings of the feed its rulesets were last made with, see `RuleFeedModule.settings`
    applied: Option[JsObject] = None,
    lastCheckAt: Long = 0L,
    lastError: Option[String] = None,
    lastChecks: Seq[PackCheck] = Seq.empty
) {
  def json: JsValue = Json.obj(
    "active"        -> active.map(_.json),
    "previous"      -> previous.map(_.json),
    "pending"       -> pending.map(_.json),
    "rejected"      -> rejected,
    "applied"       -> applied,
    "last_check_at" -> lastCheckAt,
    "last_error"    -> lastError,
    "last_checks"   -> JsArray(lastChecks.map(_.json))
  )

  def summary: JsValue = Json.obj(
    "active"        -> active.map(_.summary),
    "previous"      -> previous.map(_.summary),
    "pending"       -> pending.map(_.summary),
    "rejected"      -> rejected,
    "last_check_at" -> lastCheckAt,
    "last_error"    -> lastError,
    "last_checks"   -> JsArray(lastChecks.map(_.json))
  )
}

object FeedState {
  def read(json: JsValue): FeedState = FeedState(
    active = (json \ "active").asOpt[JsObject].flatMap(FeedVersion.read),
    previous = (json \ "previous").asOpt[JsObject].flatMap(FeedVersion.read),
    pending = (json \ "pending").asOpt[JsObject].flatMap(FeedVersion.read),
    rejected = (json \ "rejected").asOpt[String],
    applied = (json \ "applied").asOpt[JsObject],
    lastCheckAt = (json \ "last_check_at").asOpt[Long].getOrElse(0L),
    lastError = (json \ "last_error").asOpt[String],
    lastChecks = (json \ "last_checks").asOpt[Seq[JsObject]].getOrElse(Seq.empty).map { c =>
      PackCheck(
        (c \ "id").asOpt[String].getOrElse(""),
        (c \ "name").asOpt[String].getOrElse(""),
        (c \ "errors").asOpt[Seq[String]].getOrElse(Seq.empty),
        (c \ "tests").asOpt[Int].getOrElse(0),
        (c \ "passed").asOpt[Int].getOrElse(0)
      )
    }
  )
}

/**
 * Keeps every rule feed's packs installed (WAF-2, WAF-3).
 *
 * A version is installed only once it has been checked here: its signature, the feed it is for, every
 * pack compiled by this gateway's engine and run against its own tests, and a version never older than the one in
 * place, so a replayed old bundle cannot take a patch away. It then waits the feed's promotion
 * delay, and each of its packs becomes a managed WAF ruleset. A rollback reinstalls the previous
 * version and refuses the one rolled back from until a newer one comes.
 *
 * What the operator chooses does not wait for a version: the packs to install and where the feed is
 * are applied to the installed one, and a ruleset switched off by hand stays off.
 *
 * Only the leader, or every node of a cluster without one, fetches and installs: workers get the
 * rulesets the way they get every entity.
 */
final class RuleFeedModule(
    env: Env,
    datastores: WafExtensionDatastores,
    states: WafExtensionState,
    engine: Seq[String] => SecLangEngine,
    statePrefix: String,
    configuration: Configuration
) {

  private given ExecutionContext = env.otoroshiExecutionContext
  private given Env              = env

  private val logger   = Logger("cloud-apim-waf-rule-feeds")
  private val ticker   = new AtomicReference[Option[Cancellable]](None)
  private val inFlight = new TrieMap[String, Boolean]()
  // the change of settings that was refused for an installed version, not to check it again at every tick
  private val refused  = new TrieMap[String, (String, RuleFeed)]()
  private val basePath = "/extensions/cloud-apim/extensions/waf/feeds"

  private val http     = new EnvHttpClient(env)
  private val files    = BundleFiles.from(configuration, logger)
  private val maxBytes = BundleFiles.maxBytes(configuration)

  def start(): Unit =
    if (!env.clusterConfig.mode.isWorker)
      ticker.set(Some(env.otoroshiScheduler.scheduleWithFixedDelay((10 + scala.util.Random.nextInt(20)).seconds, 30.seconds)(() => tick())))

  def stop(): Unit = ticker.getAndSet(None).foreach(_.cancel())

  private def stateKey(id: String): String = s"$statePrefix:rulefeeds:state:$id"

  def state(id: String): Future[FeedState] =
    env.datastores.redis.get(stateKey(id)).map(_.flatMap(bs => Try(Json.parse(bs.utf8String)).toOption).map(FeedState.read).getOrElse(FeedState()))

  private def save(id: String, state: FeedState): Future[FeedState] =
    env.datastores.redis.setBS(stateKey(id), ByteString(Json.stringify(state.json)), None, None).map(_ => state)

  private def tick(): Unit = {
    val now = System.currentTimeMillis()
    states.allRuleFeeds().filter(_.usable).foreach { feed =>
      if (inFlight.putIfAbsent(feed.id, true).isEmpty) {
        state(feed.id)
          .flatMap { s =>
            if (s.pending.exists(p => p.since + feed.promotionDelaySeconds * 1000L <= now)) promote(feed).map(_ => ())
            else if (s.lastCheckAt + feed.refreshIntervalSeconds * 1000L <= now) refresh(feed).map(_ => ())
            else if (s.active.exists(a => changed(feed, s) && !refused.get(feed.id).contains((a.version, feed)))) settle(feed, s).map(_ => ())
            else Future.successful(())
          }
          .recover { case e => logger.error(s"rule feed '${feed.name}' could not be refreshed", e) }
          .andThen { case _ => inFlight.remove(feed.id) }
      }
    }
  }

  private def fetch(feed: RuleFeed): Future[Either[String, String]] =
    if (feed.url.startsWith("file:")) Future(files.read(feed.url))
    else
      http
        .call(HttpCall("GET", feed.url, feed.headers.toSeq, None, feed.timeoutMillis.millis, maxBytes = Some(maxBytes)))
        .map(res => if (res.status == 200) Right(res.body) else Left(s"the feed answered ${res.status}"))
        .recover { case e => Left(s"could not reach the feed: ${e.getMessage}") }

  /**
   * Why a bundle is not for this feed, if it is not.
   *
   * A signature says who made a bundle, not which feed it is for, and one key can sign those of several.
   * The bundle says it: it must name what the feed expects, or else what the signed version in place named.
   */
  private def foreign(feed: RuleFeed, state: FeedState, bundle: RuleBundle): Option[String] = {
    val inPlace  = state.active.orElse(state.pending).filter(_.signedBy.isDefined).flatMap(_.bundle).map(_.feed)
    val expected = Some(feed.bundleFeed).filter(_.nonEmpty).orElse(inPlace.filter(_.nonEmpty))
    expected.filter(_ != bundle.feed).map { name =>
      s"version ${bundle.version} is a bundle of ${if (bundle.feed.isEmpty) "no named feed" else s"the feed '${bundle.feed}'"}, this one takes those of '$name' (bundle_feed)"
    }
  }

  /** The packs of a version this feed installs, checked by the local engine. */
  def check(feed: RuleFeed, bundle: RuleBundle): Seq[PackCheck] =
    RuleBundles.check(bundle.packs.filter(p => feed.installs(p.id)), engine)

  /** Fetches the feed, checks what it serves, and stages it when it is new and sound. */
  def refresh(feed: RuleFeed): Future[FeedState] = state(feed.id).flatMap { current =>
    val now = System.currentTimeMillis()
    def failed(error: String, checks: Seq[PackCheck] = Seq.empty) = refuse(feed, current.copy(lastCheckAt = now), error, checks)
    fetch(feed).flatMap {
      case Left(error)   => failed(error)
      case Right(served) =>
        RuleBundles.open(served, feed.trustedKeys, feed.allowUnsigned).flatMap(v => foreign(feed, current, v.bundle).toLeft(v)) match {
          case Left(error)     => failed(error)
          case Right(verified) =>
            val bundle  = verified.bundle
            val known   = current.active.exists(_.version == bundle.version) || current.pending.exists(_.version == bundle.version)
            val older   = current.active.exists(_.publishedAt > bundle.publishedAt)
            // the key it was checked with may be gone since, and the feed still serve it with one that is trusted
            def signed(v: FeedVersion) = if (v.version == bundle.version && v.raw == verified.raw) v.copy(signedBy = verified.signedBy) else v
            if (known) settle(feed, current.copy(active = current.active.map(signed), pending = current.pending.map(signed), lastCheckAt = now, lastError = None))
            else if (current.rejected.contains(bundle.version)) failed(s"version ${bundle.version} was rolled back from, waiting for a newer one")
            else if (older) failed(s"version ${bundle.version} is older than the installed ${current.active.get.version}, a feed never goes back on its own")
            else {
              val checks = check(feed, bundle)
              if (checks.exists(!_.ok)) failed(unfit(bundle.version, checks), checks)
              else {
                val staged = FeedVersion(bundle.version, bundle.publishedAt, now, verified.signedBy, verified.raw, since = now, checked = checks.map(_.id))
                logger.info(s"rule feed '${feed.name}': version ${bundle.version} checked, ${checks.map(_.tests).sum} pack tests passed")
                save(feed.id, current.copy(pending = Some(staged), lastCheckAt = now, lastError = None, lastChecks = checks)).flatMap { s =>
                  if (feed.promotionDelaySeconds <= 0L) promote(feed).map(_.getOrElse(s)) else Future.successful(s)
                }
              }
            }
        }
    }
  }

  private def unfit(version: String, checks: Seq[PackCheck]): String =
    checks.find(!_.ok).map(c => s"version $version refused: pack '${c.id}' ${c.errors.head}").getOrElse("")

  private def refuse(feed: RuleFeed, state: FeedState, reason: String, checks: Seq[PackCheck]): Future[FeedState] = {
    val error = com.cloud.apim.otoroshi.extensions.waf.reputation.SourceUrl.scrub(reason, feed.url)
    logger.warn(s"rule feed '${feed.name}': $error")
    save(feed.id, state.copy(lastError = Some(error), lastChecks = checks))
  }

  /** What the rulesets of a feed follow without waiting for its next version: its packs, and where it is. */
  private def settings(feed: RuleFeed): JsObject = feed.location.jsonWithKey ++ Json.obj("packs" -> feed.packs.distinct.sorted)

  private def changed(feed: RuleFeed, state: FeedState): Boolean = state.active.isDefined && !state.applied.contains(settings(feed))

  /** Applies the settings the feed has now to the installed version, all of them or none, and saves its state. */
  private def settle(feed: RuleFeed, current: FeedState): Future[FeedState] = current.active match {
    case Some(active) if changed(feed, current) =>
      val carried = active.bundle.toSeq.flatMap(_.packs.map(_.id))
      val unknown = feed.packs.filterNot(carried.contains)
      val note    = s"version ${active.version} carries no pack ${unknown.mkString("'", "', '", "'")}"
      // no name it knows: more likely a typo than a wish to switch every ruleset off
      val typo    =
        if (carried.isEmpty || carried.exists(feed.installs)) false.vfuture
        else datastores.wafRulesetDatastore.findAll(force = true).map(_.exists(r => managedBy(feed, r) && r.enabled))
      typo.flatMap {
        case true  => Left((s"$note, its rulesets are left as they are", Seq.empty)).vfuture
        case false => install(feed, active)
      }.flatMap {
        case Right(installed)      =>
          val error = if (refused.remove(feed.id).isDefined) None else current.lastError
          save(feed.id, current.copy(active = Some(installed), applied = Some(settings(feed)), lastError = Option.when(unknown.nonEmpty)(note).orElse(error)))
        case Left((error, checks)) =>
          refused.put(feed.id, (active.version, feed))
          refuse(feed, current, error, checks)
      }
    case _                                      => save(feed.id, current)
  }

  /** Installs the pending version now, whatever is left of its delay. */
  def promote(feed: RuleFeed): Future[Either[String, FeedState]] = state(feed.id).flatMap { current =>
    current.pending match {
      case None          => Future.successful(Left("nothing is waiting to be installed"))
      case Some(pending) =>
        installTrusted(feed, pending).flatMap {
          case Right(installed)      =>
            save(
              feed.id,
              current.copy(
                active = Some(installed.copy(since = System.currentTimeMillis())),
                previous = current.active,
                pending = None,
                applied = Some(settings(feed))
              )
            ).map(Right(_))
          // it no longer waits: the next refresh takes it from the start, with the packs and the keys of now
          case Left((error, checks)) => refuse(feed, current.copy(pending = None), error, checks).map(_ => Left(error))
        }
    }
  }

  /** Installs a version that is not the installed one: by now its key may not be trusted any more. */
  private def installTrusted(feed: RuleFeed, version: FeedVersion): Future[Either[(String, Seq[PackCheck]), FeedVersion]] =
    if (!trusted(feed, version)) Left((s"version ${version.version} is not signed by a key that is still trusted, it is not installed", Seq.empty)).vfuture
    else version.bundle.flatMap(foreign(feed, FeedState(), _)) match {
      case Some(error) => Left((error, Seq.empty)).vfuture
      case None        => install(feed, version)
    }

  /** Puts the previous version back, and refuses the one rolled back from until a newer one comes. */
  def rollback(feed: RuleFeed): Future[Either[String, FeedState]] = state(feed.id).flatMap { current =>
    (current.active, current.previous) match {
      case (Some(active), Some(previous)) =>
        installTrusted(feed, previous).flatMap {
          case Right(installed) =>
            save(
              feed.id,
              current.copy(
                active = Some(installed),
                previous = Some(active),
                pending = None,
                rejected = Some(active.version),
                applied = Some(settings(feed))
              )
            ).map(Right(_))
          case Left((error, _)) => Future.successful(Left(error))
        }
      case _                              => Future.successful(Left("there is no previous version to go back to"))
    }
  }

  /** The managed ruleset a pack becomes. Its id is stable across versions, so configs keep it. */
  def managedId(feedId: String, packId: String): String =
    s"rule-feed_${feedId.stripPrefix("rule-feed_").replaceAll("[^A-Za-z0-9_-]", "_")}_$packId"

  private def owner(feed: RuleFeed): String = s"rule-feed:${feed.id}"

  private def managedBy(feed: RuleFeed, ruleset: WafRuleset): Boolean = ruleset.metadata.get("managed_by").contains(owner(feed))

  /** Switched off by its feed, not by hand. */
  private def retired(ruleset: WafRuleset): Boolean = !ruleset.enabled && ruleset.metadata.contains("retired_in")

  /** Whether the key a version was checked with is trusted now. */
  private def trusted(feed: RuleFeed, version: FeedVersion): Boolean =
    feed.allowUnsigned || version.signedBy.exists(feed.trustedKeys.flatMap(RuleBundles.publicKey).map(RuleBundles.fingerprint).contains)

  /**
   * Why packs that were left out when their version was checked cannot be installed, if they cannot.
   *
   * They go through what a new version does: signed by a key trusted now, compiled, and tested.
   */
  private def vet(feed: RuleFeed, version: FeedVersion, packs: Seq[RulePack]): Option[(String, Seq[PackCheck])] = {
    if (packs.isEmpty) None
    else if (!trusted(feed, version)) Some((s"version ${version.version} is not signed by a key that is still trusted, pack '${packs.head.id}' is not installed", Seq.empty))
    else {
      val checks = RuleBundles.check(packs, engine)
      Option.when(checks.exists(!_.ok))((unfit(version.version, checks), checks))
    }
  }

  /**
   * Makes the rulesets of a version, for the packs the feed asks for, or none of them and says why.
   *
   * What this version already made is kept as it is: an edit lasts until the next one.
   */
  private def install(feed: RuleFeed, version: FeedVersion): Future[Either[(String, Seq[PackCheck]), FeedVersion]] = version.bundle match {
    case None         => Left((s"version ${version.version} no longer parses", Seq.empty)).vfuture
    case Some(bundle) =>
      // from the store: the state may not know yet what an operator just switched off
      datastores.wafRulesetDatastore.findAll(force = true).flatMap { stored =>
        val wanted  = bundle.packs.filter(p => feed.installs(p.id))
        val fresh   = wanted.filterNot { p =>
          stored.exists(r => r.id == managedId(feed.id, p.id) && r.metadata.get("feed_version").contains(version.version) && !r.metadata.contains("retired_in"))
        }
        vet(feed, version, fresh.filterNot(p => version.checked.contains(p.id))) match {
          case Some(refusal) => Left(refusal).vfuture
          case None          =>
            val made    = fresh.map { pack =>
              val id = managedId(feed.id, pack.id)
              WafRuleset(
                location = feed.location,
                id = id,
                name = pack.name,
                description = pack.description,
                tags = Seq("managed", pack.kind),
                metadata = Map(
                  "managed_by"   -> owner(feed),
                  "feed"         -> feed.name,
                  "feed_version" -> version.version,
                  "pack_id"      -> pack.id,
                  "pack_kind"    -> pack.kind
                ) ++ Option.when(pack.references.nonEmpty)("references" -> pack.references.mkString(" ")),
                enabled = stored.find(_.id == id).forall(r => r.enabled || retired(r)),
                rules = pack.rules
              )
            }
            val others  = stored.filter(r => managedBy(feed, r) && !made.exists(_.id == r.id))
            // a pack that is no longer carried, or no longer asked for, is disabled, not deleted: a
            // config still naming it says so, rather than silently protecting less. Once per version: one
            // switched on again by hand since is an edit like another
            val dropped = others.filter { r =>
              r.enabled && !wanted.exists(p => managedId(feed.id, p.id) == r.id) && !r.metadata.get("retired_in").contains(version.version)
            }
            val moved   = others.map { r =>
              val here = r.copy(location = feed.location)
              if (dropped.contains(r)) here.copy(enabled = false, metadata = r.metadata + ("retired_in" -> version.version)) else here
            }
            val all     = made ++ moved.filterNot(others.contains)
            Future.sequence(all.map(r => datastores.wafRulesetDatastore.set(r))).map { _ =>
              states.updateRulesets(states.allRulesets().filterNot(r => all.exists(_.id == r.id)) ++ all)
              logger.info(s"rule feed '${feed.name}': version ${version.version} installed, ${wanted.size} packs")
              if (dropped.nonEmpty)
                logger.warn(s"rule feed '${feed.name}': rulesets switched off, the WAF configs that list them run without their rules: ${dropped.map(_.name).mkString(", ")}")
              Right(version.copy(checked = (version.checked ++ wanted.map(_.id)).distinct))
            }
        }
      }
  }

  def statuses(reader: Reader): Future[JsValue] =
    Future
      .sequence(states.allRuleFeeds().filter(reader.reads).map(feed => state(feed.id).map(s => Json.obj("id" -> feed.id, "name" -> feed.name, "state" -> s.summary))))
      .map(JsArray(_))

  // -----------------------------------------------------------------------------------------------
  // backoffice
  // -----------------------------------------------------------------------------------------------

  private def withJsonBody(body: Option[Source[ByteString, ?]])(f: JsValue => Future[Result]): Future[Result] = body match {
    case None         => Results.Ok(Json.obj("done" -> false, "error" -> "no body")).vfuture
    case Some(source) =>
      source.runFold(ByteString.empty)(_ ++ _)(using env.otoroshiMaterializer).flatMap { raw =>
        Try(Json.parse(raw.utf8String)).toOption match {
          case None       => Results.Ok(Json.obj("done" -> false, "error" -> "invalid json body")).vfuture
          case Some(json) => f(json)
        }
      }
  }

  private def withFeed(json: JsValue)(f: RuleFeed => Future[Result]): Future[Result] =
    (json \ "id").asOpt[String].flatMap(states.ruleFeed) match {
      case None       => Results.Ok(Json.obj("done" -> false, "error" -> "no such rule feed")).vfuture
      case Some(feed) => f(feed)
    }

  private def answer(result: Future[Either[String, FeedState]]): Future[Result] = result.map {
    case Left(error)  => Results.Ok(Json.obj("done" -> false, "error" -> error))
    case Right(state) => Results.Ok(Json.obj("done" -> true, "state" -> state.summary))
  }

  def backofficeAuthRoutes(): Seq[AdminExtensionBackofficeAuthRoute] = Seq(
    AdminExtensionBackofficeAuthRoute(
      method = "GET",
      path = s"$basePath/_status",
      wantsBody = false,
      handle = (_, _, user, _) => statuses(Reader.of(user)).map(s => Results.Ok(Json.obj("feeds" -> s)))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_refresh",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(json => withFeed(json)(feed => answer(refresh(feed).map(Right(_)))))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_promote",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(json => withFeed(json)(feed => answer(promote(feed))))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_rollback",
      wantsBody = true,
      handle = (_, _, _, body) => withJsonBody(body)(json => withFeed(json)(feed => answer(rollback(feed))))
    ),
    // what a bundle's author or its CI runs before publishing: the same checks, nothing installed
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = s"$basePath/_check",
      wantsBody = true,
      handle = (_, _, _, body) =>
        withJsonBody(body) { json =>
          val served  = (json \ "served").asOpt[String].orElse((json \ "bundle").toOption.map(Json.stringify)).getOrElse("")
          val keys    = (json \ "trusted_keys").asOpt[Seq[String]].getOrElse(Seq.empty)
          val unsigned = (json \ "allow_unsigned").asOpt[Boolean].getOrElse(keys.isEmpty)
          RuleBundles.open(served, keys, unsigned) match {
            case Left(error)     => Results.Ok(Json.obj("done" -> false, "error" -> error)).vfuture
            case Right(verified) =>
              val checks = RuleBundles.check(verified.bundle.packs, engine)
              Results
                .Ok(
                  Json.obj(
                    "done"      -> checks.forall(_.ok),
                    "feed"      -> verified.bundle.feed,
                    "version"   -> verified.bundle.version,
                    "signed_by" -> verified.signedBy,
                    "packs"     -> JsArray(checks.map(_.json))
                  )
                )
                .vfuture
          }
        }
    )
  )
}
