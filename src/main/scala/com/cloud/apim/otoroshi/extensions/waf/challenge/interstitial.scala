package com.cloud.apim.otoroshi.extensions.waf.challenge

import com.cloud.apim.otoroshi.extensions.waf.entities.ChallengeProvider
import play.api.libs.json.*

/**
 * The page a challenged caller is served.
 *
 * Self-contained for the `pow` kind: no external script, no font, no analytics, nothing that leaves
 * the page. The solver runs in a Web Worker so the tab stays responsive while it grinds, and the
 * whole exchange is one POST back to the same URL — which avoids needing a separate verify endpoint
 * on the protected host, and keeps the cookie same-origin by construction.
 */
object Interstitial {

  val submissionHeader: String = "X-CloudApim-Challenge"

  /**
   * What the worker runs: the nonces are tried one after the other, until one solves the puzzle as
   * [[Pow.solves]] checks it.
   *
   * SHA-256 is written here because `crypto.subtle` only exists on a page served with TLS, and gives
   * its digests through a promise, which costs far more than the digest itself.
   */
  val workerSource: String =
    """var K = new Int32Array([
      |  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
      |  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
      |  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
      |  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
      |  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
      |  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
      |  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
      |  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2]);
      |var W = new Int32Array(64), H = new Int32Array(8);
      |
      |// the digest of the first `length` bytes, in H. What follows them is overwritten by the padding
      |function sha256(bytes, length) {
      |  var end = ((length + 72) >> 6) << 6, i;
      |  bytes[length] = 0x80;
      |  for (i = length + 1; i < end - 4; i++) bytes[i] = 0;
      |  for (i = 0; i < 4; i++) bytes[end - 1 - i] = (length * 8) >>> (i * 8);
      |  H[0] = 0x6a09e667; H[1] = 0xbb67ae85; H[2] = 0x3c6ef372; H[3] = 0xa54ff53a;
      |  H[4] = 0x510e527f; H[5] = 0x9b05688c; H[6] = 0x1f83d9ab; H[7] = 0x5be0cd19;
      |  for (var at = 0; at < end; at += 64) {
      |    for (i = 0; i < 16; i++) {
      |      var p = at + i * 4;
      |      W[i] = (bytes[p] << 24) | (bytes[p + 1] << 16) | (bytes[p + 2] << 8) | bytes[p + 3];
      |    }
      |    for (i = 16; i < 64; i++) {
      |      var x = W[i - 15], y = W[i - 2];
      |      W[i] = W[i - 16] + W[i - 7] +
      |        (((x >>> 7) | (x << 25)) ^ ((x >>> 18) | (x << 14)) ^ (x >>> 3)) +
      |        (((y >>> 17) | (y << 15)) ^ ((y >>> 19) | (y << 13)) ^ (y >>> 10));
      |    }
      |    var a = H[0], b = H[1], c = H[2], d = H[3], e = H[4], f = H[5], g = H[6], h = H[7];
      |    for (i = 0; i < 64; i++) {
      |      var t1 = (h + (((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7))) +
      |        ((e & f) ^ (~e & g)) + K[i] + W[i]) | 0;
      |      var t2 = ((((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10))) +
      |        ((a & b) ^ (a & c) ^ (b & c))) | 0;
      |      h = g; g = f; f = e; e = (d + t1) | 0; d = c; c = b; b = a; a = (t1 + t2) | 0;
      |    }
      |    H[0] += a; H[1] += b; H[2] += c; H[3] += d; H[4] += e; H[5] += f; H[6] += g; H[7] += h;
      |  }
      |}
      |
      |function leadingZeroBits() {
      |  var i = 0;
      |  while (i < 8 && H[i] === 0) i++;
      |  return i === 8 ? 256 : i * 32 + Math.clz32(H[i]);
      |}
      |
      |self.onmessage = function (e) {
      |  var prefix = new TextEncoder().encode(e.data.challenge + ":"), difficulty = e.data.difficulty;
      |  // room for the nonce and the padding
      |  var bytes = new Uint8Array(prefix.length + 128);
      |  bytes.set(prefix);
      |  for (var nonce = 0; ; nonce++) {
      |    var text = String(nonce);
      |    for (var i = 0; i < text.length; i++) bytes[prefix.length + i] = text.charCodeAt(i);
      |    sha256(bytes, prefix.length + text.length);
      |    if (leadingZeroBits() >= difficulty) { postMessage({ done: true, nonce: text }); return; }
      |    if (nonce % 50000 === 49999) postMessage({ done: false, attempts: nonce + 1 });
      |  }
      |};
      |""".stripMargin

  def render(provider: ChallengeProvider, challenge: IssuedChallenge): String = {
    val payload = Json.stringify(challenge.payload)
    val title   = escape(provider.title)
    val message = escape(provider.message)
    val vendorScript =
      if (provider.isVendor && provider.widgetScriptUrl.trim.nonEmpty)
        s"""<script src="${escapeAttr(provider.widgetScriptUrl)}" async defer></script>"""
      else ""

    s"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="robots" content="noindex, nofollow">
<title>$title</title>
<style>
  :root {
    --bg: #f4f5f3; --surface: #fff; --text: #16191a; --muted: #5d6360;
    --border: #dfe1dc; --accent: #1f5e4e;
  }
  @media (prefers-color-scheme: dark) {
    :root { --bg: #131513; --surface: #1b1f1d; --text: #e9e8e1; --muted: #a3aaa6;
            --border: #2e322f; --accent: #6fbfa3; }
  }
  * { box-sizing: border-box; }
  body { margin: 0; min-height: 100vh; display: grid; place-items: center; background: var(--bg);
         color: var(--text); font-family: system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; }
  .card { background: var(--surface); border: 1px solid var(--border); border-radius: 8px;
          padding: 1.75rem 2rem; max-width: 30rem; width: calc(100% - 2rem); }
  h1 { font-size: 1.25rem; margin: 0 0 .6rem; }
  p { color: var(--muted); line-height: 1.55; margin: 0 0 1.2rem; }
  .bar { height: 6px; background: var(--border); border-radius: 3px; overflow: hidden; }
  .bar > i { display: block; height: 100%; width: 0%; background: var(--accent); transition: width .25s; }
  .status { font-size: .85rem; color: var(--muted); margin-top: .7rem; }
  noscript { color: var(--muted); }
</style>
</head>
<body>
<div class="card">
  <h1>$title</h1>
  <p>$message</p>
  <div class="bar" role="progressbar" aria-live="polite" aria-label="Verification progress"><i id="bar"></i></div>
  <div class="status" id="status">Starting…</div>
  <noscript><p>This check needs JavaScript. Enable it, or contact the site owner for another way in.</p></noscript>
</div>
$vendorScript
<script>
(function () {
  var payload = $payload;
  var bar = document.getElementById('bar');
  var status = document.getElementById('status');
  var header = ${Json.stringify(JsString(submissionHeader))};

  function submit(body) {
    status.textContent = 'Verifying…';
    var headers = { 'Content-Type': 'application/json' };
    headers[header] = JSON.stringify(body);
    fetch(window.location.href, { method: 'POST', headers: headers, credentials: 'same-origin', body: '{}' })
      .then(function (r) {
        if (r.ok || r.status === 204) { window.location.reload(); }
        else { status.textContent = 'Verification failed. Reloading to try again…'; setTimeout(function () { window.location.reload(); }, 2500); }
      })
      .catch(function () { status.textContent = 'Network problem. Retrying…'; setTimeout(function () { window.location.reload(); }, 2500); });
  }

  if (payload.kind === 'vendor') {
    status.textContent = 'Waiting for the verification widget…';
    var holder = document.createElement('div');
    holder.innerHTML = payload.widget;
    document.querySelector('.card').insertBefore(holder, document.querySelector('.bar'));
    // vendors expose their answer through a named field rather than a common callback api,
    // so watch for the field to be filled rather than guessing at each vendor's javascript
    var tries = 0;
    var timer = setInterval(function () {
      tries++;
      bar.style.width = Math.min(95, tries) + '%';
      var el = document.querySelector('[name="' + payload.response_field + '"]');
      // some write the state of the widget there while it works, as .UNSTARTED: a value with a leading dot is not an answer
      if (el && el.value && el.value.charAt(0) !== '.') { clearInterval(timer); bar.style.width = '100%'; submit({ token: el.value }); }
      if (tries > 300) { clearInterval(timer); status.textContent = 'The verification widget did not respond.'; }
    }, 400);
    return;
  }

  var workerSource = ${Json.stringify(JsString(workerSource))};

  function failed() {
    status.textContent = 'This check could not run in your browser. Reload the page, or contact the site owner for another way in.';
  }

  // a content security policy that refuses the worker makes its creation throw, or fail later: it depends on the browser
  var worker;
  try {
    worker = new Worker(URL.createObjectURL(new Blob([workerSource], { type: 'application/javascript' })));
  } catch (e) { failed(); return; }
  worker.onerror = function () { failed(); };
  var expected = Math.pow(2, payload.difficulty);
  worker.onmessage = function (ev) {
    if (ev.data.done) {
      bar.style.width = '100%';
      submit({ challenge: payload.challenge, nonce: ev.data.nonce });
    } else {
      bar.style.width = Math.min(95, Math.floor((ev.data.attempts / expected) * 100)) + '%';
      status.textContent = 'Working… ' + ev.data.attempts.toLocaleString() + ' attempts';
    }
  };
  worker.postMessage({ challenge: payload.challenge, difficulty: payload.difficulty });
})();
</script>
</body>
</html>"""
  }

  private def escape(v: String): String =
    v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

  private def escapeAttr(v: String): String = escape(v).replace("\"", "&quot;")
}
