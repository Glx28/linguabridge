package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.BindException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL

class ReaderFeedTest {
    @Test
    fun occupiedPreferredPortFallsBackAndRootRedirectsToCurrentLanguage() {
        val blocker = ServerSocket()
        blocker.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        val activeLanguage = arrayOf("fr")
        val server = LocalMigakuReaderServer.startWithFallback(
            ReaderFeed(), "b".repeat(48), blocker.localPort,
        ) { activeLanguage[0] }
        try {
            assertTrue(server.boundPort != blocker.localPort)
            assertTrue(server.boundPort in 1024..65535)
            val connection = URL(server.address).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 2_000
            connection.readTimeout = 2_000
            try {
                assertEquals(302, connection.responseCode)
                assertEquals("/read/fr", connection.getHeaderField("Location"))
            } finally {
                connection.disconnect()
            }

            activeLanguage[0] = "ja"
            val redirected = URL(server.address).openConnection() as HttpURLConnection
            redirected.instanceFollowRedirects = false
            redirected.connectTimeout = 2_000
            redirected.readTimeout = 2_000
            try {
                assertEquals(302, redirected.responseCode)
                assertEquals("/read/ja", redirected.getHeaderField("Location"))
            } finally {
                redirected.disconnect()
            }
        } finally {
            server.close()
            blocker.close()
        }
    }

    @Test
    fun loopbackReaderCanRestartOnTheSamePortAfterAClientDisconnects() {
        val port = ServerSocket(0).use { it.localPort }
        val token = "a".repeat(48)
        val first = LocalMigakuReaderServer(ReaderFeed(), token, port)
        try {
            first.start()
            val competing = LocalMigakuReaderServer(ReaderFeed(), token, port)
            try {
                try {
                    competing.start()
                    throw AssertionError("a second live listener bound the same loopback port")
                } catch (_: BindException) {
                    // Address reuse must allow restart after close, not a second live listener.
                }
            } finally {
                competing.close()
            }
            val health = URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection
            health.connectTimeout = 2_000
            health.readTimeout = 2_000
            try {
                assertEquals(200, health.responseCode)
                health.inputStream.use { it.readBytes() }
            } finally {
                health.disconnect()
            }
        } finally {
            first.close()
        }

        val restarted = LocalMigakuReaderServer(ReaderFeed(), token, port)
        try {
            restarted.start()
            val secondHealth = URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection
            secondHealth.connectTimeout = 2_000
            secondHealth.readTimeout = 2_000
            assertEquals(200, secondHealth.responseCode)
            secondHealth.inputStream.use { it.readBytes() }
            secondHealth.disconnect()
        } finally {
            restarted.close()
        }
    }

    @Test
    fun routesAndPreservesExactUnicodeByLanguage() {
        val feed = ReaderFeed()
        feed.publish("zh", "append", "zh-1", "我在 Discord 上看到消息。")
        feed.publish("ja", "append", "ja-1", "今日は晴れです。")
        feed.publish("fr", "append", "fr-1", "Bonjour, je vous remercie.")

        assertEquals("我在 Discord 上看到消息。", feed.snapshot("zh").events.single().text)
        assertEquals("今日は晴れです。", feed.snapshot("ja").events.single().text)
        assertEquals("Bonjour, je vous remercie.", feed.snapshot("fr").events.single().text)
        assertEquals(3, feed.snapshot("zh").sequence.toInt())
    }

    @Test
    fun appendReplaceAndRemoveMaintainCurrentFeed() {
        val feed = ReaderFeed()
        feed.publish("ja", "append", "one", "一つ目です。")
        feed.publish("ja", "append", "two", "二つ目です。")
        feed.publish("ja", "remove", "one", "")
        assertEquals(listOf("two"), feed.snapshot("ja").events.map { it.eventId })

        feed.publish("ja", "replace", "three", "置き換えました。")
        assertEquals(listOf("three"), feed.snapshot("ja").events.map { it.eventId })
    }

    @Test
    fun clearRemovesVisibleAndRetainedTextButNotOtherLanguages() {
        val feed = ReaderFeed()
        feed.publish("zh", "append", "zh-1", "中文句子。")
        feed.publish("fr", "append", "fr-1", "Phrase française.")
        val beforeClear = feed.snapshot("zh").sequence

        assertEquals(1, feed.clear("zh"))

        val changed = feed.snapshot("zh", beforeClear)
        assertEquals(listOf("clear"), changed.events.map { it.action })
        assertTrue(feed.snapshot("zh").events.isEmpty())
        assertEquals(listOf("Phrase française."), feed.snapshot("fr").events.map { it.text })
        assertFalse(changed.events.any { it.text.contains("中文句子") })
    }

    @Test
    fun retriesOfTheSameFeedOperationAreIdempotent() {
        val feed = ReaderFeed()
        val first = feed.publish("fr", "append", "capture-17", "Aujourd’hui, je lis.")
        val revisionAfterFirst = feed.snapshot("fr").revision

        val retry = feed.publish("fr", "append", "capture-17", "Aujourd’hui, je lis.")

        assertEquals(first, retry)
        assertEquals(revisionAfterFirst, feed.snapshot("fr").revision)
        assertEquals(listOf("capture-17"), feed.snapshot("fr").events.map { it.eventId })
        assertEquals(1, feed.snapshot("fr").events.size)
    }

    @Test
    fun reusingAnOperationIdWithDifferentPayloadFailsWithoutMutation() {
        val feed = ReaderFeed()
        feed.publish("ja", "append", "capture-18", "今日は晴れです。")
        val revisionAfterFirst = feed.snapshot("ja").revision

        try {
            feed.publish("ja", "append", "capture-18", "今日は雨です。")
            throw AssertionError("expected conflicting operation ID rejection")
        } catch (_: IllegalArgumentException) {
            // The same retry key cannot identify two different payloads.
        }

        assertEquals(revisionAfterFirst, feed.snapshot("ja").revision)
        assertEquals(listOf("今日は晴れです。"), feed.snapshot("ja").events.map { it.text })
    }

    @Test
    fun idempotencyLedgerIsBounded() {
        val feed = ReaderFeed(maxRememberedOperations = 2)
        feed.publish("zh", "append", "one", "第一句。")
        feed.publish("zh", "append", "two", "第二句。")
        feed.publish("zh", "append", "three", "第三句。")

        // The oldest key may be forgotten, but the recent retry remains safe.
        val revision = feed.snapshot("zh").revision
        feed.publish("zh", "append", "three", "第三句。")
        assertEquals(revision, feed.snapshot("zh").revision)
        assertEquals(listOf("one", "two", "three"), feed.snapshot("zh").events.map { it.eventId })
    }

    @Test
    fun appendReplaceAndRemoveAreIsolatedForEveryReaderLanguage() {
        val feed = ReaderFeed()
        val samples = mapOf(
            "zh" to listOf("中文第一句。", "中文第二句。", "中文替换句。"),
            "ja" to listOf("日本語の一文です。", "二文目です。", "置き換えた文です。"),
            "fr" to listOf("Je lis un livre.", "Je lis encore.", "Je préfère ce texte."),
        )

        for ((language, sentences) in samples) {
            feed.publish(language, "append", "$language-one", sentences[0])
            feed.publish(language, "append", "$language-two", sentences[1])
        }
        for ((language, sentences) in samples) {
            assertEquals(listOf("$language-one", "$language-two"), feed.snapshot(language).events.map { it.eventId })
            assertEquals(sentences.take(2), feed.snapshot(language).events.map { it.text })
        }

        // Removing an item from one route must not affect same-ID content in another route.
        feed.publish("zh", "remove", "zh-one", "")
        assertEquals(listOf("ja-one", "ja-two"), feed.snapshot("ja").events.map { it.eventId })
        assertEquals(listOf("fr-one", "fr-two"), feed.snapshot("fr").events.map { it.eventId })

        // Replace is local to one selected-language route; other feeds remain intact.
        feed.publish("ja", "replace", "ja-replacement", samples.getValue("ja")[2])
        assertEquals(listOf("ja-replacement"), feed.snapshot("ja").events.map { it.eventId })
        assertEquals(listOf("fr-one", "fr-two"), feed.snapshot("fr").events.map { it.eventId })
        assertEquals(listOf("zh-two"), feed.snapshot("zh").events.map { it.eventId })
    }

    @Test
    fun newReaderReceivesBoundedCurrentFeedAndTrimEvent() {
        val feed = ReaderFeed(maxEvents = 100, maxVisibleItems = 3)
        repeat(5) { feed.publish("zh", "append", "item-$it", "第${it + 1}句。") }
        val initial = feed.snapshot("zh")
        assertEquals(listOf("item-2", "item-3", "item-4"), initial.events.map { it.eventId })

        val incremental = feed.snapshot("zh", after = 3)
        assertTrue(incremental.events.any { it.action == "remove" && it.eventId == "item-0" })
        assertTrue(incremental.events.any { it.action == "append" && it.eventId == "item-3" })
        assertFalse(incremental.reset)
    }

    @Test
    fun resetsClientWhenItFallsBehindEventHistory() {
        val feed = ReaderFeed(maxEvents = 2, maxVisibleItems = 2)
        repeat(4) { feed.publish("fr", "append", "f-$it", "Bonjour $it.") }
        val reset = feed.snapshot("fr", after = 1)
        assertTrue(reset.reset)
        assertEquals(listOf("f-2", "f-3"), reset.events.map { it.eventId })
    }

    @Test
    fun rejectsUnsupportedLanguagesAndInvalidAppendPayloads() {
        val feed = ReaderFeed()
        for (language in listOf("en", "", "zh-Hant")) {
            try {
                feed.publish(language, "append", "x", "text")
                throw AssertionError("expected invalid language rejection")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
        }
        for (text in listOf("", "  \n")) {
            try {
                feed.publish("fr", "append", "x", text)
                throw AssertionError("expected blank text rejection")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
        }
        assertTrue(feed.snapshot("fr").events.isEmpty())
    }

    @Test
    fun rejectsOversizedText() {
        val feed = ReaderFeed(maxTextCharacters = 10)
        try {
            feed.publish("zh", "append", "large", "中".repeat(11))
            throw AssertionError("expected text size rejection")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }

    @Test
    fun loopbackPostPolicyRequiresTokenOriginAndJsonFetchContext() {
        val token = "a".repeat(48)
        val good = mapOf(
            "host" to "127.0.0.1:18766",
            "x-bridge-token" to token,
            "content-type" to "application/json; charset=utf-8",
            "origin" to "http://127.0.0.1:18766",
            "sec-fetch-site" to "same-origin",
        )
        assertTrue(isAuthorizedLocalPost(good, token, 18766))
        assertFalse(isAuthorizedLocalPost(good + ("origin" to "http://attacker.example"), token, 18766))
        assertFalse(isAuthorizedLocalPost(good + ("sec-fetch-site" to "cross-site"), token, 18766))
        assertFalse(isAuthorizedLocalPost(good + ("host" to "192.168.1.20:18766"), token, 18766))
        assertFalse(isAuthorizedLocalPost(good + ("x-bridge-token" to "wrong"), token, 18766))
    }

    @Test
    fun readerHtmlUsesMigakuPaletteSemanticTextAndLocalToken() {
        val token = "a".repeat(48)
        val html = readerHtml("fr", token)
        assertTrue(html.contains("<html lang=\"fr\">"))
        assertTrue(html.contains("#0a002a"))
        assertTrue(html.contains("white-space:pre-line"))
        assertTrue(html.contains("scrollIntoView({block:'end',inline:'nearest',behavior:'smooth'}"))
        assertTrue(html.contains("new ResizeObserver"))
        assertTrue(html.contains("scheduleFollow()"))
        assertTrue(html.contains("y<lastScrollY-2"))
        assertFalse(html.contains("interactionUntil"))
        assertTrue(html.contains("followLatest"))
        assertTrue(html.contains("#202047"))
        assertTrue(html.contains("<article id=\"reading-feed\""))
        assertTrue(html.contains("<lingua-reader-controls></lingua-reader-controls>"))
        assertTrue(html.contains("attachShadow({mode:'open'})"))
        assertTrue(html.contains("controls.innerHTML=`<style>"))
        assertTrue(html.contains("id=\"reader-status-toggle\" class=\"status\""))
        assertTrue(html.contains("aria-expanded=\"false\""))
        assertTrue(html.contains("id=\"reader-status-details\" hidden"))
        assertTrue(html.contains("lingua-reader-controls{position:fixed;top:max(.5rem,env(safe-area-inset-top));right:1rem"))
        assertTrue(html.contains("padding:3.5rem 1.5rem 4rem"))
        assertTrue(html.contains("statusToggle.addEventListener('click'"))
        assertTrue(html.contains("p.textContent=event.text"))
        assertTrue(html.contains("token=\"$token\""))
        assertFalse(html.contains("canvas"))
    }

    @Test
    fun readerHtmlUpdateContractAppendsWithoutReplacingExistingAnnotationDom() {
        val languages = mapOf("zh" to "Chinese", "ja" to "Japanese", "fr" to "French")
        for ((language, label) in languages) {
            val html = readerHtml(language, "a".repeat(48))
            val script = Regex("<script>(.*?)</script>", RegexOption.DOT_MATCHES_ALL)
                .find(html)?.groupValues?.get(1) ?: throw AssertionError("reader script missing for $language")

            assertTrue(html.contains("<html lang=\"$language\">"))
            assertTrue(html.contains("id=\"state\" role=\"status\" aria-live=\"polite\">$label · Connecting</span>"))
            assertTrue(html.contains("aria-label=\"$label reader status: Connecting\""))
            assertTrue(html.contains("<lingua-reader-controls></lingua-reader-controls>"))
            assertTrue(script.contains("attachShadow({mode:'open'})"))
            assertTrue(script.contains("const status=controls.querySelector('#state')"))
            assertTrue(script.contains("statusDetails.hidden=!expanded"))
            assertTrue(script.contains("/api/current?language=${'$'}{lang}&after=${'$'}{lastSequence}"))
            assertTrue(script.contains("if(event.action==='replace')feed.replaceChildren();"))
            assertTrue(script.contains("if(event.action==='remove'){document.querySelector("))
            assertTrue(script.contains("?.remove();continue;}"))
            assertTrue(script.contains("p.dataset.captureId=event.event_id;"))
            assertTrue(script.contains("p.textContent=event.text;feed.append(p);"))

            // Appends touch only the new paragraph. Existing Migaku token markup and a lookup
            // surface elsewhere in the WebView are left in place by the generated update code.
            assertFalse(script.contains("feed.innerHTML"))
            assertFalse(script.contains("feed.replaceChildren();const p"))
            assertFalse(script.contains("window.location"))
        }
    }

    @Test
    fun readerControlsAreOutsideTheMigakuReadableLightDom() {
        val html = readerHtml("zh", "a".repeat(48))
        val lightDom = html.substringBefore("<script>")
        assertTrue(lightDom.contains("<lingua-reader-controls></lingua-reader-controls>"))
        assertFalse(lightDom.contains("Chinese · Connecting"))
        assertFalse(lightDom.contains("Clear text"))
        assertFalse(lightDom.contains("reader-status-toggle"))
        assertFalse(lightDom.contains("reader-clear"))
        assertTrue(html.contains("Chinese · Connecting"))
        assertTrue(html.contains("Clear text"))
    }

    @Test
    fun captureJsonRequiresExactTypesFieldsAndSupportedLanguage() {
        val parsed = parseCapturePayload("""{"language":"zh","event_id":"e-1","text":"你好","action":"append"}""")
        assertEquals(CapturePayload("zh", "append", "e-1", "你好"), parsed)
        assertEquals("append", parseCapturePayload("""{"language":"fr","event_id":"e-2","text":"Bonjour"}""").action)

        val invalid = listOf(
            """{"language":"en","event_id":"e","text":"English"}""",
            """{"language":"ja","event_id":"e","text":"日本語","extra":true}""",
            """{"language":"fr","event_id":4,"text":"Bonjour"}""",
            """{"language":"fr","event_id":"e","text":false}""",
            "[]",
            "not-json",
        )
        invalid.forEach { body ->
            try {
                parseCapturePayload(body)
                throw AssertionError("expected payload rejection: $body")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
        }
    }

    @Test
    fun acknowledgmentJsonIsStrictAndDoesNotClaimParsing() {
        assertEquals(ReaderAck("android-reader-ja", "dom_inserted", 14),
            parseAckPayload("""{"client_id":"android-reader-ja","stage":"dom_inserted","sequence":14}"""))
        val invalid = listOf(
            """{"client_id":"x","stage":"parsed","sequence":1}""",
            """{"client_id":"x","stage":"dom_inserted","sequence":-1}""",
            """{"client_id":"x","stage":"dom_inserted","sequence":1.2}""",
            """{"client_id":"x","stage":"dom_inserted","sequence":1,"extra":true}""",
        )
        invalid.forEach { body ->
            try {
                parseAckPayload(body)
                throw AssertionError("expected acknowledgment rejection: $body")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
        }
    }
}
