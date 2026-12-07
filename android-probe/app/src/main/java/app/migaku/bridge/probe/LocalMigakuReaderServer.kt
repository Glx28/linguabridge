package app.migaku.bridge.probe

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Minimal HTTP/1.1 loopback server. It is started only from the user-visible foreground service. */
class LocalMigakuReaderServer(
    private val feed: ReaderFeed,
    private val token: String,
    private val port: Int = DEFAULT_PORT,
    private val activeLanguage: () -> String = { "zh" },
) : AutoCloseable {
    companion object {
        const val DEFAULT_PORT = 18766
        private const val MAX_HEADER_BYTES = 12 * 1024
        private const val MAX_BODY_BYTES = 44 * 1024
        private const val SOCKET_TIMEOUT_MS = 4_000

        /** Keep the familiar port when free; otherwise ask the OS for a free one. */
        fun startWithFallback(
            feed: ReaderFeed,
            token: String,
            preferredPort: Int = DEFAULT_PORT,
            activeLanguage: () -> String = { "zh" },
        ): LocalMigakuReaderServer {
            val preferred = LocalMigakuReaderServer(feed, token, preferredPort, activeLanguage)
            try {
                preferred.start()
                return preferred
            } catch (error: java.net.BindException) {
                preferred.close()
                if (preferredPort == 0) throw error
                val dynamic = LocalMigakuReaderServer(feed, token, 0, activeLanguage)
                try {
                    dynamic.start()
                    return dynamic
                } catch (fallbackError: Exception) {
                    dynamic.close()
                    fallbackError.addSuppressed(error)
                    throw fallbackError
                }
            }
        }
    }

    private val closed = AtomicBoolean(false)
    private val workers = ThreadPoolExecutor(
        2, 4, 20, TimeUnit.SECONDS, ArrayBlockingQueue(16),
        { runnable -> Thread(runnable, "migaku-reader-http-worker").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private lateinit var listener: ServerSocket
    private var acceptThread: Thread? = null

    init {
        require(token.matches(Regex("[a-f0-9]{48}"))) { "token must be a 192-bit lowercase hex value" }
        require(port == 0 || port in 1024..65535) { "port must be zero for dynamic allocation or an unprivileged TCP port" }
    }

    private var actualPort: Int? = null
    val boundPort: Int get() = checkNotNull(actualPort) { "server has not started" }
    val address: String get() = "http://127.0.0.1:$boundPort"

    @Synchronized
    fun start() {
        check(acceptThread == null) { "server already started" }
        val socket = ServerSocket()
        // Permit a quick restart when the prior process closed this listener
        // but its final HTTP connection is still in TIME_WAIT. A live listener
        // continues to prevent another process from binding this address/port.
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 16)
        listener = socket
        actualPort = socket.localPort
        acceptThread = Thread(::acceptLoop, "migaku-reader-http-accept").apply {
            isDaemon = true
            start()
        }
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            try {
                val client = listener.accept()
                client.soTimeout = SOCKET_TIMEOUT_MS
                try {
                    workers.execute { handle(client) }
                } catch (_: RuntimeException) {
                    client.close()
                }
            } catch (exception: IOException) {
                if (!closed.get()) continue
                return
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { listener.close() }
        workers.shutdownNow()
        acceptThread?.join(1_000)
    }

    private data class HttpRequest(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun handle(socket: Socket) {
        socket.use { client ->
            try {
                val request = readRequest(BufferedInputStream(client.getInputStream()))
                val uri = URI(request.target)
                when {
                    request.method == "GET" && uri.path in setOf("", "/") ->
                        redirect(client, "/read/${activeLanguage().takeIf { it in ReaderFeed.languages } ?: "zh"}")
                    request.method == "GET" && uri.path == "/health" -> json(client, 200, JSONObject()
                        .put("status", "ok").put("bound", "127.0.0.1").put("port", boundPort))
                    request.method == "GET" && uri.path.startsWith("/read/") -> {
                        val language = uri.path.removePrefix("/read/")
                        if (language !in ReaderFeed.languages) error(client, 404, "unknown reader language")
                        else html(client, readerHtml(language, token))
                    }
                    request.method == "GET" && uri.path == "/api/current" -> current(client, uri)
                    request.method == "POST" && uri.path == "/api/capture" -> capture(client, request)
                    request.method == "POST" && uri.path == "/api/ack" -> acknowledge(client, request)
                    else -> error(client, 404, "not found")
                }
            } catch (exception: BodyTooLarge) {
                error(client, 413, "request body too large")
            } catch (_: Exception) {
                runCatching { error(client, 400, "invalid request") }
            }
        }
    }

    private fun readRequest(input: BufferedInputStream): HttpRequest {
        val requestLine = readLine(input, MAX_HEADER_BYTES) ?: throw IOException("missing request line")
        val parts = requestLine.split(' ', limit = 3)
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw IOException("invalid request line")
        val headers = linkedMapOf<String, String>()
        var consumed = requestLine.length + 2
        while (true) {
            val line = readLine(input, MAX_HEADER_BYTES - consumed) ?: throw IOException("incomplete headers")
            consumed += line.length + 2
            if (consumed > MAX_HEADER_BYTES) throw BodyTooLarge()
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) throw IOException("invalid header")
            headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length < 0 || length > MAX_BODY_BYTES) throw BodyTooLarge()
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(body, offset, length - offset)
            if (count <= 0) throw IOException("incomplete request body")
            offset += count
        }
        return HttpRequest(parts[0].uppercase(), parts[1], headers, body)
    }

    private fun readLine(input: BufferedInputStream, limit: Int): String? {
        val output = ByteArrayOutputStream()
        var previous = -1
        while (output.size() <= limit) {
            val byte = input.read()
            if (byte < 0) return if (output.size() == 0) null else throw IOException("incomplete HTTP line")
            if (previous == '\r'.code && byte == '\n'.code) {
                val bytes = output.toByteArray()
                return String(bytes, 0, maxOf(0, bytes.size - 1), StandardCharsets.ISO_8859_1)
            }
            output.write(byte)
            previous = byte
        }
        throw BodyTooLarge()
    }

    private fun validatePost(client: Socket, request: HttpRequest): Boolean {
        if (!isAuthorizedLocalPost(request.headers, token, boundPort)) {
            error(client, 403, "local reader rejected this POST")
            return false
        }
        val contentType = request.headers["content-type"]?.substringBefore(';')?.trim()?.lowercase()
        if (contentType != "application/json") {
            error(client, 415, "Content-Type must be application/json")
            return false
        }
        return true
    }

    private fun current(client: Socket, uri: URI) {
        val query = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }
            .mapNotNull { component ->
                val pair = component.split('=', limit = 2)
                if (pair.size == 2) pair[0] to java.net.URLDecoder.decode(pair[1], "UTF-8") else null
            }.toMap()
        val language = query["language"].orEmpty()
        if (language !in ReaderFeed.languages) return error(client, 400, "language must be zh, ja, or fr")
        val after = query["after"]?.toLongOrNull() ?: 0L
        if (after < 0) return error(client, 400, "after must be non-negative")
        val snapshot = feed.snapshot(language, after)
        val items = JSONArray()
        snapshot.events.forEach { item -> items.put(eventJson(item)) }
        json(client, 200, JSONObject()
            .put("language", snapshot.language)
            .put("sequence", snapshot.sequence)
            .put("revision", snapshot.revision)
            .put("reset", snapshot.reset)
            .put("events", items))
    }

    private fun capture(client: Socket, request: HttpRequest) {
        if (!validatePost(client, request)) return
        val payload = try {
            parseCapturePayload(String(request.body, StandardCharsets.UTF_8))
        } catch (exception: IllegalArgumentException) {
            return error(client, 400, exception.message ?: "invalid capture JSON")
        }
        val event = try {
            feed.publish(payload.language, payload.action, payload.eventId, payload.text)
        } catch (exception: IllegalArgumentException) {
            return error(client, 400, exception.message ?: "invalid capture")
        }
        json(client, 201, JSONObject()
            .put("status", "server_accepted")
            .put("revision", feed.snapshot(payload.language).revision)
            .put("event", eventJson(event))
            .put("event_id", event.eventId)
            .put("language", event.language)
            .put("action", event.action)
            .put("text", event.text)
            .put("sequence", event.sequence))
    }

    private val acknowledgments = linkedMapOf<String, JSONObject>()

    private fun acknowledge(client: Socket, request: HttpRequest) {
        if (!validatePost(client, request)) return
        val ack = try {
            parseAckPayload(String(request.body, StandardCharsets.UTF_8))
        } catch (exception: IllegalArgumentException) {
            return error(client, 400, exception.message ?: "invalid acknowledgment")
        }
        synchronized(acknowledgments) {
            val record = JSONObject().put("stage", ack.stage).put("sequence", ack.sequence)
                .put("at", System.currentTimeMillis())
            acknowledgments[ack.clientId] = record
            while (acknowledgments.size > 128) acknowledgments.remove(acknowledgments.keys.first())
        }
        json(client, 200, JSONObject().put("stage", ack.stage).put("sequence", ack.sequence))
    }

    private fun eventJson(event: ReaderFeed.Event): JSONObject = JSONObject()
        .put("sequence", event.sequence)
        .put("event_id", event.eventId)
        .put("language", event.language)
        .put("action", event.action)
        .put("text", event.text)
        .put("created_at", event.createdAt)

    private fun html(client: Socket, content: String) = respond(client, 200, "text/html; charset=utf-8", content.toByteArray())

    private fun redirect(client: Socket, location: String) {
        val headers = "HTTP/1.1 302 Found\r\n" +
            "Location: $location\r\n" +
            "Cache-Control: no-store\r\n" +
            "Content-Length: 0\r\n" +
            "Connection: close\r\n\r\n"
        client.getOutputStream().write(headers.toByteArray(StandardCharsets.ISO_8859_1))
    }

    private fun json(client: Socket, status: Int, value: JSONObject) = respond(
        client, status, "application/json; charset=utf-8", value.toString().toByteArray(StandardCharsets.UTF_8),
    )

    private fun error(client: Socket, status: Int, message: String) = json(
        client, status, JSONObject().put("error", message),
    )

    private fun respond(client: Socket, status: Int, type: String, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"
            201 -> "Created"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            413 -> "Payload Too Large"
            415 -> "Unsupported Media Type"
            else -> "Error"
        }
        val csp = if (type.startsWith("text/html")) {
            "Content-Security-Policy: default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'\r\n"
        } else ""
        val headers = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $type\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n" + csp +
            "Content-Length: ${body.size}\r\n\r\n"
        val output = client.getOutputStream()
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private class BodyTooLarge : IOException()
}

internal data class CapturePayload(val language: String, val action: String, val eventId: String, val text: String)
internal data class ReaderAck(val clientId: String, val stage: String, val sequence: Long)

private fun strictObject(rawJson: String, required: Set<String>, allowed: Set<String>): JSONObject {
    require(rawJson.toByteArray(StandardCharsets.UTF_8).size <= 44 * 1024) { "request body too large" }
    val payload = try { JSONObject(rawJson) } catch (_: Exception) {
        throw IllegalArgumentException("body must be a JSON object")
    }
    val keys = payload.keys().asSequence().toSet()
    require(keys.containsAll(required) && keys.all { it in allowed }) {
        "JSON has missing or unsupported fields"
    }
    return payload
}

private fun JSONObject.requireString(key: String): String {
    val value = opt(key)
    require(value is String) { "$key must be a string" }
    return value
}

internal fun parseCapturePayload(rawJson: String): CapturePayload {
    val allowed = setOf("language", "action", "event_id", "text")
    val payload = strictObject(rawJson, setOf("language", "event_id", "text"), allowed)
    val language = payload.requireString("language")
    require(language in ReaderFeed.languages) { "language must be zh, ja, or fr" }
    val action = if (payload.has("action")) payload.requireString("action") else "append"
    require(action in ReaderFeed.actions) { "action must be append, replace, remove, or clear" }
    return CapturePayload(language, action, payload.requireString("event_id"), payload.requireString("text"))
}

internal fun parseAckPayload(rawJson: String): ReaderAck {
    val payload = strictObject(rawJson, setOf("client_id", "stage", "sequence"), setOf("client_id", "stage", "sequence"))
    val clientId = payload.requireString("client_id")
    require(clientId.isNotBlank() && clientId.length <= 128) { "client_id must be 1..128 characters" }
    val stage = payload.requireString("stage")
    require(stage in setOf("browser_received", "dom_inserted")) { "unsupported acknowledgment stage" }
    val rawSequence = payload.opt("sequence")
    require(rawSequence is Number) { "sequence must be an integer" }
    val sequence = rawSequence.toLong()
    require(sequence >= 0 && rawSequence.toDouble() == sequence.toDouble()) { "sequence must be a non-negative integer" }
    return ReaderAck(clientId, stage, sequence)
}

internal fun isAuthorizedLocalPost(headers: Map<String, String>, expectedToken: String, port: Int): Boolean {
    val host = headers["host"]?.lowercase() ?: return false
    if (host !in setOf("127.0.0.1:$port", "localhost:$port")) return false
    if (!MessageDigest.isEqual(
            headers["x-bridge-token"].orEmpty().toByteArray(StandardCharsets.UTF_8),
            expectedToken.toByteArray(StandardCharsets.UTF_8),
        )) return false
    val origin = headers["origin"]
    if (origin != null && origin.lowercase() != "http://$host") return false
    val fetchSite = headers["sec-fetch-site"]?.lowercase()
    if (fetchSite != null && fetchSite !in setOf("same-origin", "none")) return false
    return true
}

internal fun readerHtml(language: String, token: String): String {
    require(language in ReaderFeed.languages)
    require(token.matches(Regex("[a-f0-9]{48}"))) { "reader token must be a 192-bit lowercase hex value" }
    val label = when (language) {
        "zh" -> "Chinese"
        "ja" -> "Japanese"
        else -> "French"
    }
    return """<!doctype html>
<html lang="$language"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Migaku live reader ($label)</title><meta name="theme-color" content="#0a002a">
<style>
:root{color-scheme:dark;--bg:#0a002a;--elevation:#202047;--elevation-2:#2b2b60;--text:#fff;--secondary:rgba(255,255,255,.6);--divider:rgba(255,255,255,.19);--purple:#b272ff;--teal:#00c7a4;--rose:#fe4670}
*{box-sizing:border-box}html,body{min-height:100%;margin:0;background:var(--bg);color:var(--text)}
body{font:400 1.25rem/1.8 Inter,system-ui,-apple-system,"Noto Sans SC","Noto Sans JP",sans-serif}
main{max-width:59.25rem;margin:0 auto;padding:3.5rem 1.5rem 4rem}
lingua-reader-controls{position:fixed;top:max(.5rem,env(safe-area-inset-top));right:1rem;z-index:4;display:block;pointer-events:none}
#reading-feed p{margin:0;padding:0 0 2rem;line-height:1.8;overflow-wrap:anywhere;white-space:pre-line}#reading-feed p+p{padding-top:1rem}
html{scroll-padding-bottom:2rem}
</style></head><body><lingua-reader-controls></lingua-reader-controls>
<main><article id="reading-feed" aria-label="Captured reading text"></article></main>
<script>(()=>{
const lang="$language", token="$token", feed=document.querySelector('#reading-feed');
// Keep operational controls in a shadow tree. Migaku's embedded Readability parser
// clones/traverses the light DOM and intentionally does not ingest UI from shadow roots.
// The native buttons remain accessible to assistive technology and keyboard users.
const controls=document.querySelector('lingua-reader-controls').attachShadow({mode:'open'});
controls.innerHTML=`<style>
:host{pointer-events:none;color:#fff;font:600 .8rem/1.2 Inter,system-ui,-apple-system,sans-serif}
.top{display:flex;align-items:flex-start;gap:.2rem;pointer-events:none}
.status{pointer-events:auto;display:flex;align-items:center;justify-content:center;gap:.55rem;width:2.75rem;height:2.75rem;margin:0;padding:0;border:0;border-radius:999px;background:transparent;color:rgba(255,255,255,.6);font:inherit;letter-spacing:.015em;cursor:pointer;box-shadow:none}
.status[aria-expanded=true]{width:auto;min-height:2.5rem;height:auto;padding:.5rem .8rem;border:1px solid rgba(255,255,255,.19);border-radius:999px 0 0 999px;background:rgba(43,43,96,.9);box-shadow:0 3px 12px rgba(0,0,0,.14);backdrop-filter:blur(10px);-webkit-backdrop-filter:blur(10px)}
.status:focus-visible,.clear:focus-visible{outline:2px solid #b272ff;outline-offset:3px}
.details{display:flex;align-items:center;gap:.55rem;white-space:nowrap}.details[hidden],.clear[hidden]{display:none}
.dot{flex:none;width:.5rem;height:.5rem;border-radius:50%;background:#00c7a4;box-shadow:0 0 0 .18rem rgba(0,199,164,.14)}
.status[data-connection=reconnecting] .dot{background:#fe4670;box-shadow:0 0 0 .18rem rgba(254,70,112,.14)}
.clear{pointer-events:auto;min-height:2.5rem;margin:0;padding:.45rem .75rem;border:1px solid rgba(255,255,255,.19);border-left:0;border-radius:0 999px 999px 0;background:rgba(43,43,96,.9);color:#fff;font:600 .75rem/1.2 Inter,system-ui,-apple-system,sans-serif;cursor:pointer;box-shadow:0 3px 12px rgba(0,0,0,.14);backdrop-filter:blur(10px);-webkit-backdrop-filter:blur(10px)}
</style><header class="top"><button id="reader-status-toggle" class="status" type="button" aria-expanded="false" aria-controls="reader-status-details" aria-label="$label reader status: Connecting"><span class="dot" aria-hidden="true"></span><span class="details" id="reader-status-details" hidden><span id="state" role="status" aria-live="polite">$label · Connecting</span></span></button><button id="reader-clear" class="clear" type="button" aria-label="Clear this language's reader text" hidden>Clear text</button></header>`;
const status=controls.querySelector('#state'), statusToggle=controls.querySelector('#reader-status-toggle'), statusDetails=controls.querySelector('#reader-status-details'), clearButton=controls.querySelector('#reader-clear');
statusToggle.addEventListener('click',()=>{const expanded=statusToggle.getAttribute('aria-expanded')!=='true';statusToggle.setAttribute('aria-expanded',String(expanded));statusDetails.hidden=!expanded;clearButton.hidden=!expanded;});
clearButton.addEventListener('click',async()=>{if(!confirm('Clear all captured text for this language from the reader?'))return;clearButton.disabled=true;try{const response=await fetch('/api/capture',{method:'POST',headers,body:JSON.stringify({language:lang,action:'clear',event_id:`clear-${'$'}{lang}-${'$'}{crypto.randomUUID()}`,text:''})});if(!response.ok)throw new Error(`HTTP ${'$'}{response.status}`);setStatus('Cleared');}catch(error){setStatus('Clear failed');status.dataset.error=error.message;}finally{clearButton.disabled=false;}});
const setStatus=value=>{status.textContent='$label · '+value;statusToggle.dataset.connection=value==='Live'?'live':'reconnecting';statusToggle.setAttribute('aria-label','$label reader status: '+value);};
const clientId=`android-reader-${'$'}{lang}-${'$'}{crypto.randomUUID()}`;let lastSequence=0,followLatest=true,lastScrollY=window.scrollY,autoFollowUntil=0,followTimer=0;
const headers={'content-type':'application/json','X-Bridge-Token':token};
const nearBottom=()=>document.documentElement.scrollHeight-(window.scrollY+window.innerHeight)<96;
const scrollLatest=()=>{if(!followLatest)return;const latest=feed.lastElementChild;if(!latest)return;autoFollowUntil=Date.now()+1000;latest.scrollIntoView({block:'end',inline:'nearest',behavior:'smooth'});lastScrollY=window.scrollY;};
const scheduleFollow=()=>{if(!followLatest)return;clearTimeout(followTimer);requestAnimationFrame(()=>{scrollLatest();followTimer=setTimeout(scrollLatest,160);setTimeout(scrollLatest,450);});};
window.addEventListener('scroll',()=>{const y=window.scrollY;if(Date.now()<=autoFollowUntil&&y>=lastScrollY-2){lastScrollY=y;return;}if(y<lastScrollY-2)followLatest=false;else if(nearBottom())followLatest=true;lastScrollY=y;},{passive:true});
// Migaku annotates incoming paragraphs asynchronously and can change line wrapping
// after the first scroll. Follow those layout changes while the reader is following
// the latest capture, without moving someone who has deliberately scrolled upward.
if('ResizeObserver'in window){let resizeTimer=0;new ResizeObserver(()=>{if(followLatest){clearTimeout(resizeTimer);resizeTimer=setTimeout(scheduleFollow,60);}}).observe(feed);}
const ack=(stage,sequence)=>fetch('/api/ack',{method:'POST',headers,body:JSON.stringify({client_id:clientId,stage,sequence})}).catch(()=>{});
async function poll(){try{
const response=await fetch(`/api/current?language=${'$'}{lang}&after=${'$'}{lastSequence}`,{cache:'no-store'});if(!response.ok)throw new Error(`HTTP ${'$'}{response.status}`);
const snapshot=await response.json();if(snapshot.reset)feed.replaceChildren();
const received=Math.max(snapshot.sequence||0,snapshot.events.length?snapshot.events[snapshot.events.length-1].sequence:lastSequence);
ack('browser_received',received);lastSequence=Math.max(lastSequence,received);
if(nearBottom())followLatest=true;
let added=false;
for(const event of snapshot.events){lastSequence=Math.max(lastSequence,event.sequence);if(event.action==='clear'){feed.replaceChildren();continue;}if(event.action==='replace')feed.replaceChildren();
if(event.action==='remove'){document.querySelector(`[data-capture-id="${'$'}{CSS.escape(event.event_id)}"]`)?.remove();continue;}
const p=document.createElement('p');p.dataset.captureId=event.event_id;p.dataset.sequence=String(event.sequence);p.textContent=event.text;feed.append(p);added=true;}
if(added&&followLatest)scheduleFollow();
if(snapshot.events.length)ack('dom_inserted',lastSequence);setStatus('Live');status.dataset.sequence=String(lastSequence);
}catch(error){setStatus('Reconnecting');status.dataset.error=error.message;}finally{setTimeout(poll,750);}}
poll();})();</script></body></html>"""
}
