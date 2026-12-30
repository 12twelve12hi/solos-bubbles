package com.daylight.solos.bubbles.core

import com.daylight.solos.bubbles.core.engine.BubbleStateEngine
import com.daylight.solos.bubbles.core.model.AvailableTarget
import com.daylight.solos.bubbles.core.model.BubbleKind
import com.daylight.solos.bubbles.core.model.BubbleTarget
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.rpc.AvailableTargetProvider
import com.daylight.solos.bubbles.core.rpc.BubblesJson
import com.daylight.solos.bubbles.core.rpc.RpcDispatcher
import com.daylight.solos.bubbles.core.rpc.RpcId
import com.daylight.solos.bubbles.core.rpc.RpcResponse
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RpcDispatcherTest {

    private fun newDispatcher(): Pair<BubbleStateEngine, RpcDispatcher> {
        var now = 1_000_000L
        val engine = BubbleStateEngine(clock = { ++now })
        val provider = AvailableTargetProvider { kinds, _, query, _ ->
            listOf(
                AvailableTarget(
                    kind = BubbleKind.APP,
                    target = BubbleTarget(packageName = "md.obsidian"),
                    label = "Obsidian",
                    resizeable = true,
                    source = "installed_app",
                ),
                AvailableTarget(
                    kind = BubbleKind.CONVERSATION,
                    target = BubbleTarget(
                        packageName = "org.telegram.messenger",
                        shortcutId = "tg-alice",
                        conversationKey = "tg:alice",
                    ),
                    label = "Alice",
                    resizeable = true,
                    source = "active_notification",
                ),
            ).filter { t ->
                (kinds == null || t.kind in kinds) &&
                    (query == null || t.label.contains(query, ignoreCase = true))
            }
        }
        return engine to RpcDispatcher(engine, provider)
    }

    private fun call(dispatcher: RpcDispatcher, json: String): RpcResponse =
        BubblesJson.decodeFromString(RpcResponse.serializer(), dispatcher.dispatchJson(json))

    @Test
    fun fullRoundTripAcrossAllControlPlaneMethods() {
        val (engine, dispatcher) = newDispatcher()

        // 1. set_agent_permission (human grants full_control to dive-ai) — test integer JSON-RPC ID too!
        val permResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":1,"caller":{"actor":"human"},"method":"bubbles.set_agent_permission","params":{"agentId":"dive-ai","permissionLevel":"full_control","allowActivePresent":true,"maxStagedBubbles":6}}""",
        )
        assertTrue(permResp.ok)
        assertEquals(RpcId.Num(1L), permResp.id)

        // 2. AI cannot modify permissions
        val permDenied = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"1b","caller":{"actor":"ai","agentId":"dive-ai"},"method":"bubbles.set_agent_permission","params":{"agentId":"dive-ai","permissionLevel":"full_control"}}""",
        )
        assertFalse(permDenied.ok)
        assertEquals(RpcId.Str("1b"), permDenied.id)
        assertEquals(ErrorCode.PERMISSION_DENIED, permDenied.error?.code)

        // 3. list_available_targets returns schema-aligned nested target + resizeable
        val targetsResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"2","caller":{"actor":"ai","agentId":"dive-ai"},"method":"bubbles.list_available_targets","params":{"query":"Obs"}}""",
        )
        assertTrue(targetsResp.ok)
        val targetsArr = targetsResp.result!!.jsonArray
        assertEquals(1, targetsArr.size)
        val firstTarget = targetsArr[0].jsonObject
        assertEquals("md.obsidian", firstTarget["target"]!!.jsonObject["packageName"]!!.jsonPrimitive.content)
        assertTrue(firstTarget["resizeable"]!!.jsonPrimitive.boolean)
        assertFalse("isResizable" in firstTarget)

        // 4. open_app (distinct components do NOT collapse!)
        val appResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"3","caller":{"actor":"ai","agentId":"dive-ai"},"method":"bubbles.open_app","params":{"packageName":"md.obsidian","component":"md.obsidian/.MainActivity","label":"Obsidian","reason":"Reference vault"}}""",
        )
        assertTrue(appResp.ok)
        val appId = appResp.result!!.jsonObject["id"]!!.jsonPrimitive.content

        // 5. open_conversation
        val convResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"4","caller":{"actor":"ai","agentId":"dive-ai"},"method":"bubbles.open_conversation","params":{"packageName":"org.telegram.messenger","shortcutId":"tg-alice","contactName":"Alice"}}""",
        )
        assertTrue(convResp.ok)
        val convId = convResp.result!!.jsonObject["id"]!!.jsonPrimitive.content

        // 6. open_link (snake_case params supported too!)
        val linkResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"5","caller":{"actor":"ai","agentId":"dive-ai"},"method":"bubbles.open_link","params":{"url":"https://daylightcomputer.com/story","reader_mode":true,"anchor_edge":"left","reason":"Reading queue"}}""",
        )
        assertTrue(linkResp.ok)
        val linkId = linkResp.result!!.jsonObject["id"]!!.jsonPrimitive.content

        // 7. update_link_state (authorized system caller)
        val linkUpdateResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"6","caller":{"actor":"system"},"method":"bubbles.update_link_state","params":{"bubbleId":"$linkId","loadState":"ready","title":"Daylight Story","readingTimeMin":4}}""",
        )
        assertTrue(linkUpdateResp.ok)
        assertEquals("Daylight Story", linkUpdateResp.result!!.jsonObject["label"]!!.jsonPrimitive.content)

        // 7b. update_status wires linkUpdate (e.g. toggling readerMode to false)
        val linkStatusUpdate = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"6b","caller":{"actor":"ai","agentId":"dive-ai"},"method":"bubbles.update_status","params":{"bubbleId":"$linkId","statusGlyph":"idle","linkUpdate":{"url":"https://daylightcomputer.com/story","readerMode":false,"loadState":"ready"}}}""",
        )
        assertTrue(linkStatusUpdate.ok)
        assertFalse(linkStatusUpdate.result!!.jsonObject["target"]!!.jsonObject["link"]!!.jsonObject["readerMode"]!!.jsonPrimitive.boolean)

        // 8. open_micro_tool
        val toolResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"7","caller":{"actor":"ai","agentId":"dive-ai"},"method":"bubbles.open_micro_tool","params":{"label":"Build Monitor","microToolSpec":{"toolType":"agent_progress","title":"Build Monitor","progressFraction":0.5}}}""",
        )
        assertTrue(toolResp.ok)
        val toolId = toolResp.result!!.jsonObject["id"]!!.jsonPrimitive.content

        // 9. set_presentation + update_status
        val presResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"8","caller":{"actor":"ai","agentId":"dive-ai"},"method":"bubbles.set_presentation","params":{"bubbleId":"$toolId","presentation":"expanded_floating"}}""",
        )
        assertTrue(presResp.ok)
        assertEquals("expanded_floating", presResp.result!!.jsonObject["presentation"]!!.jsonPrimitive.content)

        val statusResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"9","caller":{"actor":"ai","agentId":"dive-ai"},"method":"bubbles.update_status","params":{"bubbleId":"$toolId","statusGlyph":"running","shortCaption":"Compiling..."}}""",
        )
        assertTrue(statusResp.ok)

        // 10. set_focus_mode (human only)
        val focusResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"10","caller":{"actor":"human"},"method":"bubbles.set_focus_mode","params":{"focusMode":"reading"}}""",
        )
        assertTrue(focusResp.ok)
        assertEquals("reading", focusResp.result!!.jsonObject["focusMode"]!!.jsonPrimitive.content)

        // 11. get_workspace
        val wsResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"11","caller":{"actor":"ai","agentId":"dive-ai"},"method":"bubbles.get_workspace","params":{}}""",
        )
        assertTrue(wsResp.ok)
        val wsResult = wsResp.result!!.jsonObject
        assertEquals(3, wsResult["dockedBubbles"]!!.jsonArray.size)
        assertEquals(1, wsResult["activeBubbles"]!!.jsonArray.size)

        // 12. dismiss (human dismisses convId)
        val disResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"12","caller":{"actor":"human"},"method":"bubbles.dismiss","params":{"bubbleId":"$convId"}}""",
        )
        assertTrue(disResp.ok)

        // 13. apply_workspace_preset preserving full widthDp/heightDp/offsetY geometry
        val presetResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"13","caller":{"actor":"ai","agentId":"dive-ai"},"method":"bubbles.apply_workspace_preset","params":{"presetName":"CustomFocus","bubbles":[{"kind":"app","packageName":"com.daylight.reader","geometry":{"anchorEdge":"left","widthDp":720,"heightDp":600,"offsetY":180}},{"kind":"link","target":{"link":{"url":"https://example.com/calm","readerMode":true}}}]}}""",
        )
        assertTrue(presetResp.ok)
        val stagedArr = presetResp.result!!.jsonObject["staged"]!!.jsonArray
        assertEquals(2, stagedArr.size)
        val readerGeom = stagedArr[0].jsonObject["geometry"]!!.jsonObject
        assertEquals("left", readerGeom["anchorEdge"]!!.jsonPrimitive.content)
        assertEquals(720, readerGeom["widthDp"]!!.jsonPrimitive.int)
        assertEquals(600, readerGeom["heightDp"]!!.jsonPrimitive.int)
        assertEquals(180, readerGeom["offsetY"]!!.jsonPrimitive.int)

        // 14. clear_ai_staged
        val clearResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"14","caller":{"actor":"human"},"method":"bubbles.clear_ai_staged","params":{"includePinned":true}}""",
        )
        assertTrue(clearResp.ok)
        assertTrue(clearResp.result!!.jsonObject["clearedCount"]!!.jsonPrimitive.int >= 1)

        // 15. get_audit_log (both array and paginated cursor views)
        val auditResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"15","caller":{"actor":"human"},"method":"bubbles.get_audit_log","params":{"limit":25}}""",
        )
        assertTrue(auditResp.ok)
        assertTrue(auditResp.result!!.jsonArray.size >= 10)

        val pagedAuditResp = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":150,"caller":{"actor":"human"},"method":"bubbles.get_audit_log","params":{"afterSeq":0,"limit":3,"paginated":true}}""",
        )
        assertTrue(pagedAuditResp.ok)
        assertEquals(RpcId.Num(150L), pagedAuditResp.id)
        val pagedResult = pagedAuditResp.result!!.jsonObject
        assertEquals(3, pagedResult["entries"]!!.jsonArray.size)
        assertTrue(pagedResult["hasMore"]!!.jsonPrimitive.boolean)

        // Sanity check malformed JSON, invalid enum & unknown method
        val badJson = BubblesJson.decodeFromString(RpcResponse.serializer(), dispatcher.dispatchJson("{not-json"))
        assertFalse(badJson.ok)
        assertEquals(ErrorCode.INVALID_ARGUMENT, badJson.error?.code)

        val badEnum = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"16a","caller":{"actor":"human"},"method":"bubbles.open_app","params":{"packageName":"md.obsidian","presentation":"totally_invalid"}}""",
        )
        assertFalse(badEnum.ok)
        assertEquals(ErrorCode.INVALID_ARGUMENT, badEnum.error?.code)

        val unknown = call(
            dispatcher,
            """{"jsonrpc":"2.0","id":"16","caller":{"actor":"human"},"method":"bubbles.nonexistent","params":{}}""",
        )
        assertFalse(unknown.ok)
        assertEquals(ErrorCode.INVALID_ARGUMENT, unknown.error?.code)
        assertTrue(engine.auditLog.size() >= 10)
        assertTrue(appId.isNotBlank())
    }
}
