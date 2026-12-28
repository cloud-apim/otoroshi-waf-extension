package com.cloud.apim.otoroshi.extensions.waf.traffic

import com.github.benmanes.caffeine.cache.RemovalCause
import com.github.blemale.scaffeine.{Cache, Scaffeine}
import play.api.Logger

import java.util.concurrent.atomic.AtomicLong

/**
 * What a node remembers per key, at most `maxKeys` of them.
 *
 * Full, it goes on taking new keys: those seen the least make room. Leaving the new ones out would
 * let whoever has many addresses fill it, and then nobody new is watched. It is said in the logs,
 * once an hour.
 */
private[waf] final class BoundedTable[V](maxKeys: Int, what: String, setting: String, logger: Logger) {

  private val saidAt = new AtomicLong(0L)

  private val cache: Cache[String, V] = Scaffeine()
    .maximumSize(maxKeys.toLong)
    // on the thread that made it full: a few entries at a time, and never more than the bound for long
    .executor((task: Runnable) => task.run())
    .evictionListener((_: String, _: V, cause: RemovalCause) => if (cause == RemovalCause.SIZE) full())
    .build[String, V]()

  private def full(): Unit = {
    val now  = System.currentTimeMillis()
    val last = saidAt.get()
    if (now - last > 3600000L && saidAt.compareAndSet(last, now))
      logger.warn(s"$maxKeys $what on this node, the ones seen the least are forgotten to watch new ones. '$setting' raises the limit")
  }

  def size: Int = {
    cache.cleanUp()
    cache.estimatedSize().toInt
  }

  def get(key: String): Option[V] = cache.getIfPresent(key)

  def getOrCreate(key: String)(create: => V): V = cache.get(key, _ => create)

  /** Takes out what `gone` says, and says how many there were. */
  def forget(gone: V => Boolean): Int = {
    val keys = cache.asMap().collect { case (key, value) if gone(value) => key }.toSeq
    cache.invalidateAll(keys)
    keys.size
  }
}
