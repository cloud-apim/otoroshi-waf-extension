package com.cloud.apim.otoroshi.extensions.waf.it

import org.apache.pekko.actor.{Actor, Props}
import otoroshi.events.AnalyticEvent
import play.api.libs.json.JsValue

import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/** The events the gateway emits, in the shape a data exporter gets them. */
object EmittedEvents {

  private class Listener(events: ConcurrentLinkedQueue[JsValue]) extends Actor {
    override def receive: Receive = {
      case e: AnalyticEvent => events.add(e.toJson(using Gateway.instance.env))
      case _                => ()
    }
  }

  /**
   * What `f` returns, and the events of `routeId` emitted while it ran.
   *
   * They are emitted off the request path, so the last ones are given a moment to come. Suites run
   * side by side on one gateway, hence the filter on the route.
   */
  def of[A](routeId: String)(f: => A): (A, Seq[JsValue]) = {
    val system   = Gateway.instance.env.analyticsActorSystem
    val events   = new ConcurrentLinkedQueue[JsValue]()
    val listener = system.actorOf(Props(new Listener(events)))
    system.eventStream.subscribe(listener, classOf[AnalyticEvent])
    try {
      val res = f
      Thread.sleep(1000L)
      (res, events.asScala.toSeq.filter(e => (e \ "@serviceId").asOpt[String].contains(routeId)))
    } finally {
      system.eventStream.unsubscribe(listener)
      system.stop(listener)
    }
  }

  def ofType(events: Seq[JsValue], name: String): Seq[JsValue] = events.filter(e => (e \ "@type").asOpt[String].contains(name))
}
