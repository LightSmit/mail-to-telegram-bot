package io.github.lightsmit.service

import kotlinx.serialization.json.*
import java.time.Instant
import kotlin.test.*

class BroadcastDraftsTest {
    private fun source(text: String, vararg spans: JsonObject): JsonObject = buildJsonObject {
        put("from", buildJsonObject { put("id", 7L); put("first_name", "Private") })
        put("text", text)
        put("entities", JsonArray(spans.toList()))
        put("forward_origin", buildJsonObject { put("type", "user") })
    }

    private fun span(type: String, start: Int, length: Int, url: String? = null) = buildJsonObject {
        put("type", type)
        put("offset", start)
        put("length", length)
        if (type == "custom_emoji") put("custom_emoji_id", "5310050397996491916")
        if (url != null) put("url", url)
    }

    @Test fun preservesNestedStylesAndUtf16() {
        val text = "👋 Канал  "
        val spans = listOf(span("custom_emoji", 0, 2), span("bold", 3, 5),
            span("text_link", 3, 5, NEWS_CHANNEL_URL))
        val content = assertNotNull(BroadcastContent.fromReply(source(text, *spans.toTypedArray()), 7))
        assertEquals(text, content.text)
        assertEquals(JsonArray(spans), content.entities)
        assertFalse(content.toString().contains("Private"))
    }

    @Test fun rejectsOtherAuthorsAndBrokenEntities() {
        assertNull(BroadcastContent.fromReply(null, 7))
        assertNull(BroadcastContent.fromReply(source("Text"), 8))
        assertNull(BroadcastContent.fromReply(source("👋", span("bold", 0, 1)), 7))
        assertNull(BroadcastContent.fromReply(source("abc", span("bold", 1, Int.MAX_VALUE)), 7))
        assertNull(BroadcastContent.fromReply(source("a".repeat(4001)), 7))
        assertNull(BroadcastContent.fromReply(source(" "), 7))
    }

    @Test fun noProfileLinksOrPrivateMentions() {
        assertNull(BroadcastContent.fromReply(source("A", span("text_mention", 0, 1)), 7))
        for (link in listOf("tg://user?id=1", "javascript:void(0)", "https://name@host", "bad url")) {
            assertNull(BroadcastContent.fromReply(source("A", span("text_link", 0, 1, link)), 7))
        }
    }

    @Test fun buttonIsOptionalAndUsesTheChannel() {
        val content = BroadcastContent("Text")
        val post = BroadcastPost(content, "all", "Канал", null)
        assertEquals("https://t.me/MailToTG", post.buttons.single().url)
        assertEquals("Канал", post.buttons.single().text)
        assertTrue(post.copy(button = null).buttons.isEmpty())
    }

    @Test fun previewIsBoundToAdminContentAndAudience() {
        val store = BroadcastDrafts()
        val draft = store.save(7, BroadcastContent("Draft"))
        val post = BroadcastPost(draft.content, "all", "Канал", draft.id)
        val token = store.tested(7, post)
        assertEquals(token, store.lastPreview(7)?.token)
        assertNull(store.current(8))
        assertNull(store.lastPreview(8))
        assertFalse(store.consume(8, post, token))
        assertFalse(store.consume(7, post.copy(content = BroadcastContent("Changed")), token))
        assertFalse(store.consume(7, post.copy(audience = "free"), token))
        assertFalse(store.consume(7, post.copy(button = "Other"), token))
        assertFalse(store.consume(7, post, null))
        assertTrue(store.consume(7, post, token))
        assertFalse(store.consume(7, post, token))
    }

    @Test fun renewalAndExpiryInvalidatePreviews() {
        var time = Instant.EPOCH
        val store = BroadcastDrafts { time }
        val draft = store.save(7, BroadcastContent("Draft"))
        val post = BroadcastPost(draft.content, "all", null, draft.id)
        val token = store.tested(7, post)
        time = time.plusSeconds(3600)
        assertFalse(store.consume(7, post, token))
        assertEquals(draft, store.current(7))
        val next = store.tested(7, post)
        store.save(7, draft.content)
        assertFalse(store.consume(7, post, next))
        time = time.plusSeconds(86400)
        assertNull(store.current(7))
        store.save(7, draft.content)
        store.clear(7)
        assertNull(store.current(7))
    }
}
