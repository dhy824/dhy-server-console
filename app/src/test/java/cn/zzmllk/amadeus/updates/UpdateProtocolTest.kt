package cn.zzmllk.amadeus.updates

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UpdateProtocolTest {
    private fun reply(project: String = "mihomo") = JSONObject().put("status", "planned").put("plan", JSONObject()
        .put("project", project).put("target", "1.20.0").put("request_id", "a".repeat(32))
        .put("plan_hash", "b".repeat(64)).put("expires", 1300L)
        .put("baseline", JSONObject().put("version", "1.19.0")))
    private fun refused(block: () -> Unit) { assertTrue(runCatching(block).isFailure) }

    @Test fun versionsUseNumericOrderingAndDoNotRecommendUnknownBuilds() {
        assertEquals("有上游新版本", UpdateProtocol.compare("1.9.0", "v1.10.0"))
        assertEquals("已安装版本领先上游", UpdateProtocol.compare("2.0.0", "1.99.9"))
        assertEquals("与上游版本一致", UpdateProtocol.compare("v1.2.3", "1.2.3"))
        for (version in listOf("dev", "1.2.3-beta.1", "99999999999.1.1", ""))
            assertEquals("版本需人工核对", UpdateProtocol.compare(version, "1.2.3"))
    }

    @Test fun astrbotBetaTagIsPreviewEvenIfGithubFlagIsFalse() {
        val release = JSONObject().put("draft", false).put("prerelease", false).put("tag_name", "v4.29.0-beta.1").put("body", "notes")
        assertEquals("预览版本，仅供查看", UpdateProtocol.release(UpdateProtocol.catalog().last(), release).status)
        refused { UpdateProtocol.release(UpdateProtocol.catalog().first(), release) }
        release.put("draft", true)
        refused { UpdateProtocol.release(UpdateProtocol.catalog().last(), release) }
    }

    @Test fun nginxTagsAreOnlyReferenceAndSortedNumerically() {
        val tags = JSONArray("[{name:'release-1.9.1'},{name:'release-1.28.3'},{name:'feature-x'}]")
        val item = UpdateProtocol.release(UpdateProtocol.catalog()[1], tags)
        assertEquals("1.28.3", item.latest)
        assertEquals("上游标签仅供参考", item.status)
    }

    @Test fun plansPreserveServerFieldsAndBindConfirmation() {
        val reply = reply()
        reply.getJSONObject("plan").put("asset", JSONObject().put("sha256", "c".repeat(64)))
        val plan = UpdateProtocol.plan(reply, "mihomo", "identity", 1000)
        assertEquals("c".repeat(64), JSONObject(plan.raw).getJSONObject("asset").getString("sha256"))
        UpdateProtocol.confirm(plan, "identity", 1299)
        refused { UpdateProtocol.confirm(plan, "other-server", 1001) }
        refused { UpdateProtocol.confirm(plan, "identity", 1300) }
        refused { UpdateProtocol.confirm(plan.copy(raw = JSONObject(plan.raw).put("project", "zako").toString()), "identity", 1299) }
        refused { UpdateProtocol.confirm(plan.copy(target = "2.0.0"), "identity", 1299) }
    }

    @Test fun invalidExpiredAndMismatchedPlansCannotBeConfirmed() {
        refused { UpdateProtocol.plan(reply(), "cliproxyapi", "identity", 1000) }
        refused { UpdateProtocol.plan(reply("astrbot"), "astrbot", "identity", 1000) }
        refused { UpdateProtocol.plan(reply(), "mihomo", "identity", 1300) }
        refused { UpdateProtocol.plan(reply(), "mihomo", "identity", 998) }
        val invalid = reply()
        invalid.getJSONObject("plan").put("request_id", "../other")
        refused { UpdateProtocol.plan(invalid, "mihomo", "identity", 1000) }
    }

    @Test fun unknownAndMismatchedReceiptsNeverUnlockAnotherUpgrade() {
        for (status in listOf("queued", "running", "not_found", "needs_attention", "unexpected"))
            assertFalse(resolved(bound(status)))
        for (status in listOf("succeeded", "rolled_back", "refused")) {
            val unbound = JSONObject().put("request_id", "a".repeat(32)).put("status", status)
            assertFalse(resolved(unbound))
            refused { resolved(unbound.put("request_id", "other")) }
            assertFalse(resolved(JSONObject().put("status", status)))
        }
    }

    @Test fun cliMajorReleaseIsShownAsRequiringCompatibilityReview() {
        val release = JSONObject().put("draft", false).put("prerelease", false).put("tag_name", "v8.1.0")
        val cli = UpdateProtocol.catalog()[2].copy(installed = "7.2.0")
        assertEquals("跨主版本，需兼容性评审", UpdateProtocol.release(cli, release).status)
        assertEquals("有上游新版本", UpdateProtocol.release(cli.copy(installed = "8.0.0"), release).status)
        assertEquals("版本需人工核对", UpdateProtocol.release(cli.copy(installed = "unknown"), release).status)
    }

    @Test fun upgradeCapabilitiesMatchTheFixedServerHelper() {
        val items = UpdateProtocol.catalog()
        assertEquals(listOf("mihomo", "nginx", "cliproxyapi", "astrbot"), items.map { it.id })
        assertTrue(items.all { UpdateProtocol.canCheckRelease(it.id) })
        assertEquals(setOf("mihomo", "nginx", "cliproxyapi"),
            items.filter { UpdateProtocol.canUpgrade(it.id) }.map { it.id }.toSet())
        assertTrue(UpdateProtocol.canCheckRelease("astrbot"))
        assertFalse(UpdateProtocol.canCheckRelease("zako"))
        for (id in listOf("astrbot", "zako", "unknown")) {
            assertFalse(UpdateProtocol.canUpgrade(id))
            refused { UpdateProtocol.plan(reply(id), id, "identity", 1000) }
            refused { UpdateProtocol.impact(id) }
            val invalid = UpdateProtocol.plan(reply(), "mihomo", "identity", 1000).copy(project = id)
            refused { UpdateProtocol.confirm(invalid, "identity", 1001) }
        }
    }

    private fun saved() = JSONObject().put("request_id", "a".repeat(32))
        .put("plan_hash", "b".repeat(64)).put("identity", "c".repeat(64)).put("resolved", false)
    private fun bound(status: String) = JSONObject().put("request_id", "a".repeat(32))
        .put("plan_hash", "b".repeat(64)).put("status", status)
    private fun resolved(reply: JSONObject) = UpdateProtocol.updatedReceipt(saved(), reply, false).getBoolean("resolved")
    private fun refusedBeforeStart() = JSONObject().put("status", "refused")
        .put("reason", "service_not_active").put("request_id", "a".repeat(32))
        .put("plan_hash", "b".repeat(64)).put("before_enqueue", true)

    @Test fun boundPreflightRefusalSurvivesReconnectAndResultQuery() {
        val previous = saved()
        val response = refusedBeforeStart()
        val accepted = UpdateProtocol.updatedReceipt(previous, response, true)
        assertFalse(previous.getBoolean("resolved"))
        assertTrue(accepted.getBoolean("resolved"))
        val restored = JSONObject(accepted.toString())
        assertTrue(UpdateProtocol.localRefusal(restored)!!.contains("任务未进入执行队列"))
        assertEquals(previous.getString("request_id"), restored.getString("request_id"))
        assertEquals(previous.getString("plan_hash"), restored.getString("plan_hash"))
        assertTrue(UpdateProtocol.updatedReceipt(previous, response, false).getBoolean("resolved"))
        val late = JSONObject().put("status", "not_found").put("request_id", previous.getString("request_id"))
        assertNotNull(UpdateProtocol.localRefusal(UpdateProtocol.updatedReceipt(restored, late, false)))
        response.remove("before_enqueue")
        assertFalse(resolved(response))
    }

    @Test fun onlyExistingSixLegacyRefusalsMayResolveWithoutAnId() {
        for (reason in listOf("maintenance_busy", "plan_expired", "plan_or_baseline_changed",
            "major_version_requires_compatibility_review", "no_newer_stable_version", "no_upgrade_in_cached_apt_index")) {
            val reply = JSONObject().put("status", "refused").put("reason", reason)
            val next = UpdateProtocol.updatedReceipt(saved(), reply, true)
            assertTrue(next.getBoolean("resolved"))
            assertNotNull(UpdateProtocol.localRefusal(next))
            assertFalse(reply.has("request_id"))
            assertFalse(UpdateProtocol.updatedReceipt(saved(), reply, false).getBoolean("resolved"))
            reply.put("production_change_started", true)
            assertFalse(UpdateProtocol.updatedReceipt(saved(), reply, true).getBoolean("resolved"))
        }
    }

    @Test fun unknownOrInconsistentRefusalsStayBlocked() {
        for (reason in listOf("check_failed", "request_id_conflict", "launch_state_unknown_query_same_request")) {
            val reply = refusedBeforeStart().put("reason", reason)
            assertFalse(UpdateProtocol.updatedReceipt(saved(), reply, true).getBoolean("resolved"))
            reply.remove("before_enqueue")
            assertFalse(UpdateProtocol.updatedReceipt(saved(), reply, true).getBoolean("resolved"))
        }
        for (field in listOf("request_id", "plan_hash")) {
            val reply = refusedBeforeStart().put(field, "wrong")
            refused { UpdateProtocol.updatedReceipt(saved(), reply, true) }
            reply.remove(field)
            assertFalse(UpdateProtocol.updatedReceipt(saved(), reply, true).getBoolean("resolved"))
        }
        for (flag in listOf(true, false, "false", 1)) {
            val reply = refusedBeforeStart().put("production_change_started", flag)
            assertFalse(UpdateProtocol.updatedReceipt(saved(), reply, true).getBoolean("resolved"))
        }
        for (reply in listOf(
            refusedBeforeStart().put("before_enqueue", "true"),
            JSONObject().put("status", "refused").put("reason", "service_not_active"),
            JSONObject().put("status", "refused").put("reason", "unrecognized"),
            JSONObject().put("status", "not_found").put("request_id", "a".repeat(32)),
            refusedBeforeStart().put("status", "running")
        )) {
            for (direct in listOf(true, false)) {
                val next = UpdateProtocol.updatedReceipt(saved(), reply, direct)
                assertFalse(next.getBoolean("resolved"))
                assertNull(UpdateProtocol.localRefusal(next))
            }
        }
    }

    @Test fun downloadProgressAndRefusalDescribeOnlyVerifiedMutationState() {
        val reply = bound("running")
            .put("phase", "download").put("downloaded_bytes", 5242880)
        assertTrue(UpdateProtocol.describe(reply).contains("已下载 5.0 MiB"))
        assertFalse(resolved(reply))
        reply.put("status", "refused").put("reason", "download_deadline_exceeded")
        assertFalse(UpdateProtocol.describe(reply).contains("程序未改动"))
        assertFalse(UpdateProtocol.describe(reply).contains("已回退"))
        reply.put("production_change_started", false)
        assertTrue(UpdateProtocol.describe(reply).contains("程序未改动"))
        assertTrue(resolved(reply))
        // A contradictory receipt must not unlock another production action.
        reply.put("production_change_started", true)
        assertFalse(resolved(reply))
        assertTrue(UpdateProtocol.describe(reply).contains("回执状态不一致"))
        reply.put("status", "needs_attention").put("reason", "rollback_requires_attention")
        assertTrue(UpdateProtocol.describe(reply).contains("回退尚未通过验证"))
        assertFalse(resolved(reply))
    }

    @Test fun malformedAndUnknownProgressDoesNotInventDownloadedSize() {
        val reply = JSONObject().put("status", "running").put("phase", "unrecognized").put("downloaded_bytes", 123)
        assertFalse(UpdateProtocol.describe(reply).contains("MiB"))
        reply.put("phase", "download").put("downloaded_bytes", -1)
        assertFalse(UpdateProtocol.describe(reply).contains("MiB"))
        reply.put("downloaded_bytes", "invalid")
        assertFalse(UpdateProtocol.describe(reply).contains("MiB"))
    }

    @Test fun genericServerFailureExplainsReceiptUncertaintyAndKeepsDownloadStage() {
        val reply = bound("refused")
            .put("reason", "operation_failed_check_receipt_and_service")
            .put("phase", "download").put("production_change_started", false)
        val message = UpdateProtocol.describe(reply)
        assertTrue(message.contains("执行失败：服务器回执未确认"))
        assertTrue(message.contains("未分类异常"))
        assertTrue(message.contains("下载官方发行包"))
        assertFalse(resolved(reply))
    }

    private val taskId = "a".repeat(32)
    private val owner = "c".repeat(64)
    private fun currentReceipt() = saved().put("project", "mihomo").put("target", "1.20.0")
    private fun success() = bound("succeeded").put("target", "1.20.0").put("backup_id", taskId)
    private fun planFor(id: String = taskId): UpdatePlan {
        val answer = reply()
        answer.getJSONObject("plan").put("request_id", id)
        return UpdateProtocol.plan(answer, "mihomo", owner, 1000L)
    }

    private class Memory : UpdateStorage {
        val files = mutableMapOf<String?, String>()
        var writes = 0
        var failAt = -1
        var badReadAt = -1
        override fun read(id: String?): String? =
            if (badReadAt == writes) "uncommitted" else files[id]
        override fun write(id: String?, text: String) {
            writes++
            check(writes != failAt) { "synthetic storage error" }
            files[id] = text
        }
        override fun historyIds() = files.keys.filterNotNull().toSet()
    }

    private fun blocked(block: () -> Unit) {
        try { block(); fail("operation unexpectedly allowed") }
        catch (_: IllegalStateException) { /* expected local gate or fixture interruption */ }
    }

    @Test fun successMustBelongToTheConfirmedTargetAndHaveNoContradictoryEvidence() {
        val reference = currentReceipt()
        for (field in listOf("request_id", "plan_hash", "target", "project", "backup_id")) {
            blocked { UpdateProtocol.updatedReceipt(reference, success().put(field, "other"), false) }
        }
        for (field in listOf("request_id", "plan_hash", "target")) {
            val minimal = success().apply { remove(field) }
            val next = UpdateProtocol.updatedReceipt(reference, minimal, false)
            assertFalse(next.getBoolean("resolved"))
            assertFalse(UpdateProtocol.receiptMessage(next, minimal).contains("升级成功"))
        }
        for ((key, value) in listOf(
            "health_complete" to false, "health_complete" to "true",
            "production_change_started" to false, "rollback_verified" to true,
            "reason" to "rollback_requires_attention", "health_stage" to "rollback_startup"
        )) {
            val bad = success().put(key, value)
            assertFalse(UpdateProtocol.updatedReceipt(reference, bad, false).getBoolean("resolved"))
        }
        assertTrue(UpdateProtocol.updatedReceipt(reference, success(), false).getBoolean("resolved"))
        assertTrue(UpdateProtocol.updatedReceipt(reference,
            success().put("health_complete", true).put("health_stage", "candidate_startup"), true).getBoolean("resolved"))
        assertTrue(resolved(bound("succeeded"))) // older local receipt without target
    }

    @Test fun workerRefusalAndRollbackNeedTheirOwnProof() {
        assertFalse(resolved(bound("refused").put("reason", "maintenance_busy")))
        assertFalse(resolved(bound("refused").put("production_change_started", false)))
        assertTrue(resolved(bound("refused").put("reason", "maintenance_busy").put("production_change_started", false)))
        val rollback = bound("rolled_back")
        assertFalse(resolved(rollback))
        for (wrong in listOf(false, "true", 1)) assertFalse(resolved(rollback.put("rollback_verified", wrong)))
        assertTrue(resolved(rollback.put("rollback_verified", true)))
        assertTrue(resolved(rollback.put("reason", "upgrade_failed_rolled_back")
            .put("production_change_started", true).put("health_stage", "rollback_startup").put("health_complete", true)))
        assertTrue(resolved(rollback.put("production_change_started", false)))
        assertFalse(resolved(rollback.put("production_change_started", "false")))
        assertFalse(resolved(rollback.put("production_change_started", true).put("health_complete", false)))
        val missing = JSONObject().put("status", "rolled_back")
        assertFalse(UpdateProtocol.receiptMessage(UpdateProtocol.updatedReceipt(saved(), missing, false), missing).contains("已回退"))
    }

    @Test fun contradictoryPrequeueClaimsRemainQueryableAfterRestart() {
        for (reason in listOf("operation_failed_check_receipt_and_service", "rollback_requires_attention",
                "upgrade_failed_rolled_back", "worker_status_unavailable", "worker_not_active_check_service_and_backup")) {
            val reply = refusedBeforeStart().put("reason", reason)
            for (direct in listOf(true, false)) {
                val rejected = UpdateProtocol.updatedReceipt(saved(), reply, direct)
                assertFalse(rejected.getBoolean("resolved"))
                assertNull(UpdateProtocol.localRefusal(rejected))
            }
            val storage = Memory()
            storage.files[null] = saved().put("before_enqueue", true).put("resolved", true).put("reason", reason).toString()
            val session = UpdateRecovery(storage)
            assertFalse(session.current()!!.getBoolean("resolved"))
            var queries = 0
            session.query(taskId, owner) {
                queries++
                assertEquals("result", it.getString("action"))
                bound("queued").put("queued_at", 1001)
            }
            assertEquals(1, queries)
            assertEquals(0, storage.writes)
        }
    }

    @Test fun invalidTimeTypesDoNotCreateOrConfirmAPlan() {
        for (wrong in listOf("1300", 1300.0, true)) {
            val answer = reply()
            answer.getJSONObject("plan").put("expires", wrong)
            refused { UpdateProtocol.plan(answer, "mihomo", owner, 1000) }
        }
        val plan = planFor()
        blocked { UpdateProtocol.confirm(plan.copy(raw = JSONObject(plan.raw).put("expires", "1300").toString()), owner, 1001) }
    }

    @Test fun failedWritesOrReadbacksNeverDispatch() {
        for (step in 1..2) for (interrupt in listOf(true, false)) {
            val store = Memory().apply { if (interrupt) failAt = step else badReadAt = step }
            var sent = 0
            blocked {
                UpdateRecovery(store).submit(planFor(), { owner }, { 1001L }, {}) {
                    sent++
                    bound("queued")
                }
            }
            assertEquals(0, sent)
        }
    }

    @Test fun restartBeforeDispatchOrAfterDroppedResponseNeverReplays() {
        for (beforeDispatch in listOf(true, false)) {
            val store = Memory()
            var sent = 0
            var queries = 0
            blocked {
                UpdateRecovery(store).submit(planFor(), { owner }, { 1001L }, { saved ->
                    assertEquals(taskId, saved.getString("request_id"))
                    assertEquals(store.files[taskId], store.files[null])
                    check(!beforeDispatch) { "synthetic restart" }
                }) {
                    sent++
                    assertEquals("execute", it.getString("action"))
                    assertEquals(taskId, it.getJSONObject("plan").getString("request_id"))
                    error("synthetic response loss")
                }
            }
            val restored = UpdateRecovery(store)
            assertFalse(restored.current()!!.getBoolean("resolved"))
            for (state in listOf("not_found", "queued", "running", "needs_attention")) {
                val evidence = bound(state)
                if (state == "not_found") evidence.remove("plan_hash")
                val answer = restored.query(taskId, owner) {
                    queries++
                    assertEquals(2, it.length())
                    assertEquals("result", it.getString("action"))
                    assertEquals(taskId, it.getString("request_id"))
                    evidence
                }
                assertFalse(answer.record.getBoolean("resolved"))
            }
            blocked { restored.submit(planFor(), { owner }, { 1001L }, {}) { sent++; success() } }
            assertEquals(if (beforeDispatch) 0 else 1, sent)
            assertEquals(4, queries)
        }
    }

    @Test fun originalConnectionAndIdAreRequiredEvenAfterRestart() {
        val store = Memory()
        var sent = 0
        var queries = 0
        val other = "d".repeat(64)
        val changed = "e".repeat(64)
        val session = UpdateRecovery(store)
        blocked { session.submit(planFor(), { other }, { 1001L }, {}) { sent++; success() } }
        assertEquals(0, store.writes)
        session.submit(planFor(), { owner }, { 1001L }, {}) { sent++; bound("queued") }
        val resumed = UpdateRecovery(store)
        for (identity in listOf(other, changed))
            blocked { resumed.query(taskId, identity) { queries++; success() } }
        blocked { resumed.query("f".repeat(32), owner) { queries++; success() } }
        val done = resumed.query(taskId, owner) { queries++; success() }
        assertTrue(done.record.getBoolean("resolved"))
        assertEquals(1, sent)
        assertEquals(1, queries)
        // A closed record remains closed even when later result lookup fails.
        val previous = store.files.toMap()
        resumed.query(taskId, owner) { bound("not_found") }
        assertEquals(previous, store.files)
        blocked { resumed.submit(planFor(), { owner }, { 1001L }, {}) { sent++; success() } }
        assertEquals(1, sent)
    }

    @Test fun connectionOrExpiryChangeDuringSavePreventsDispatch() {
        for (switch in listOf(true, false)) {
            val store = Memory()
            var sent = 0
            var identity = owner
            var now = 1001L
            blocked {
                UpdateRecovery(store).submit(planFor(), { identity }, { now }, {
                    if (switch) identity = "f".repeat(64) else now = 1300
                }) { sent++; success() }
            }
            assertEquals(0, sent)
            assertFalse(UpdateRecovery(store).current()!!.getBoolean("resolved"))
        }
    }

    @Test fun authoritativeRefusalIsReusedLocallyButLostLegacyReplyIsNeverInvented() {
        val store = Memory()
        store.files[null] = currentReceipt().toString()
        val session = UpdateRecovery(store)
        val old = JSONObject().put("status", "refused").put("reason", "maintenance_busy")
        assertFalse(session.query(taskId, owner) { old }.record.getBoolean("resolved"))
        assertTrue(session.query(taskId, owner) { refusedBeforeStart() }.record.getBoolean("resolved"))
        val verified = UpdateRecovery(store).query(taskId, owner) { throw AssertionError("unexpected request") }
        assertTrue(verified.message.contains("未进入执行队列"))
    }

    @Test fun missingPointerAllowsOnlyOriginalIdQueryForAnUnambiguousOrphan() {
        val storage = Memory()
        storage.files[taskId] = currentReceipt().toString()
        val recovery = UpdateRecovery(storage)
        assertFalse(recovery.current()!!.getBoolean("resolved"))
        blocked { recovery.submit(planFor("e".repeat(32)), { owner }, { 1001L }, {}) { throw AssertionError("execute") } }
        assertFalse(recovery.query(taskId, owner) { bound("not_found") }.record.getBoolean("resolved"))
        val other = "e".repeat(32)
        storage.files[other] = saved().put("request_id", other).toString()
        blocked { recovery.current() }
        storage.files.remove(other)
        storage.files[null] = currentReceipt().put("plan_hash", "e".repeat(64)).toString()
        blocked { recovery.current() }
        assertEquals(0, storage.writes)
    }

    @Test fun lateResultAndSecondInstanceCannotReplaceOutstandingWork() {
        val storage = Memory()
        val first = UpdateRecovery(storage)
        val second = UpdateRecovery(storage)
        var firstSent = 0
        var secondSent = 0
        val newer = "e".repeat(32)
        first.submit(planFor(), { owner }, { 1001L }, {}) {
            firstSent++
            blocked { second.submit(planFor(newer), { owner }, { 1001L }, {}) { secondSent++; success() } }
            bound("queued")
        }
        blocked {
            first.query(taskId, owner) {
                second.query(taskId, owner) { success() }
                second.submit(planFor(newer), { owner }, { 1001L }, {}) {
                    secondSent++
                    bound("queued").put("request_id", newer)
                }
                success()
            }
        }
        assertEquals(1, firstSent)
        assertEquals(1, secondSent)
        assertEquals(newer, first.current()!!.getString("request_id"))
        assertFalse(first.current()!!.getBoolean("resolved"))
    }

    @Test fun failedTerminalCommitKeepsOriginalRequestAvailableToQuery() {
        for (failure in listOf(3, 4)) {
            val storage = Memory().apply { failAt = failure }
            var sends = 0
            blocked { UpdateRecovery(storage).submit(planFor(), { owner }, { 1001L }, {}) { sends++; success() } }
            val restored = UpdateRecovery(storage)
            assertFalse(restored.current()!!.getBoolean("resolved"))
            assertTrue(restored.query(taskId, owner) { success() }.record.getBoolean("resolved"))
            assertEquals(1, sends)
        }
    }

    @Test fun droppedExecuteResponsesCannotStartASecondWorker() {
        for (mode in listOf("legacy", "durable", "worker")) {
            val storage = Memory()
            var sends = 0
            var queries = 0
            var queued = 0
            var starts = 0
            val missing = JSONObject().put("request_id", taskId).put("status", "not_found")
            var proof = missing
            fun assistant(request: JSONObject): JSONObject {
                if (request.getString("action") == "execute") {
                    sends++
                    assertEquals(2, request.length())
                    assertEquals(taskId, request.getJSONObject("plan").getString("request_id"))
                    assertNotNull(storage.files[null])
                    assertEquals(storage.files[taskId], storage.files[null])
                    when (mode) {
                        "legacy" -> proof = missing
                        "durable" -> proof = refusedBeforeStart()
                        "worker" -> { queued++; starts++; proof = success() }
                    }
                    error("synthetic disconnect")
                }
                assertEquals("result", request.getString("action"))
                assertEquals(2, request.length())
                assertEquals(taskId, request.getString("request_id"))
                queries++
                return proof
            }
            blocked { UpdateRecovery(storage).submit(planFor(), { owner }, { 1001L }, {}, ::assistant) }
            val resumed = UpdateRecovery(storage)
            assertEquals(0, queries)
            val observed = resumed.query(taskId, owner, ::assistant)
            assertEquals(mode != "legacy", observed.record.getBoolean("resolved"))
            blocked { observed.messageFor("d".repeat(64), taskId) }
            blocked { observed.messageFor(owner, "e".repeat(32)) }
            assertTrue(observed.messageFor(owner, taskId).isNotBlank())
            UpdateRecovery(storage).query(taskId, owner, ::assistant)
            blocked { resumed.submit(planFor(), { owner }, { 1001L }, {}, ::assistant) }
            assertEquals(1, sends)
            assertEquals(if (mode == "durable") 1 else 2, queries)
            assertEquals(if (mode == "worker") 1 else 0, queued)
            assertEquals(queued, starts)
        }
    }

    @Test fun ambiguousLocalProofAndDamagedFlagsNeverUnlock() {
        val store = Memory()
        store.files[null] = saved().put("resolved", true).put("reason", "plan_expired")
            .put("before_enqueue", true).put("production_change_started", true).toString()
        val recovery = UpdateRecovery(store)
        assertFalse(recovery.current()!!.getBoolean("resolved"))
        recovery.query(taskId, owner) { bound("queued") }
        for (wrong in listOf(1, "true", JSONObject.NULL)) {
            store.files[null] = saved().put("resolved", wrong).toString()
            blocked { recovery.current() }
        }
        assertEquals(0, store.writes)
    }

    @Test fun exceptionOrCancellationAfterDispatchPreservesOnlyOneOriginalRequest() {
        for (failure in listOf(java.io.IOException("offline"), java.util.concurrent.CancellationException())) {
            val storage = Memory()
            var executions = 0
            var lookups = 0
            val first = runCatching {
                UpdateRecovery(storage).submit(planFor(), { owner }, { 1001L }, {}) {
                    executions++
                    assertEquals("execute", it.getString("action"))
                    throw failure
                }
            }
            assertSame(failure, first.exceptionOrNull())
            val before = storage.files.toMap()
            val resumed = UpdateRecovery(storage)
            val interrupted = runCatching {
                resumed.query(taskId, owner) {
                    lookups++
                    assertEquals("result", it.getString("action"))
                    assertEquals(taskId, it.getString("request_id"))
                    throw failure
                }
            }
            assertSame(failure, interrupted.exceptionOrNull())
            assertEquals(before, storage.files)
            blocked { resumed.submit(planFor("e".repeat(32)), { owner }, { 1002L }, {}) { executions++; success() } }
            val done = UpdateRecovery(storage).query(taskId, owner) {
                lookups++
                assertEquals(2, it.length())
                assertEquals(taskId, it.getString("request_id"))
                assertEquals("result", it.getString("action"))
                success()
            }
            assertTrue(done.record.getBoolean("resolved"))
            assertEquals(1, executions)
            assertEquals(2, lookups)
        }
    }

    @Test fun mismatchAndInvalidRepliesCannotChangeTheRecoveryPointer() {
        val storage = Memory()
        storage.files[null] = currentReceipt().toString()
        val before = storage.files.toMap()
        val session = UpdateRecovery(storage)
        for (name in listOf("request_id", "plan_hash", "project", "backup_id", "target")) {
            blocked { session.query(taskId, owner) { success().put(name, "other") } }
            assertEquals(before, storage.files)
        }
        for (value in listOf("unexpected", "rollback_requires_attention", "operation_failed_check_receipt_and_service")) {
            val answer = session.query(taskId, owner) { bound("needs_attention").put("reason", value) }
            assertFalse(answer.record.getBoolean("resolved"))
            assertEquals(before, storage.files)
        }
        assertEquals(0, storage.writes)
        assertTrue(session.query(taskId, owner) { success() }.record.getBoolean("resolved"))
    }

    @Test fun damagedRefusalWithoutMarkerCannotGrantANewConfirmation() {
        val storage = Memory()
        val previous = saved().put("resolved", true)
        storage.files[null] = previous.toString()
        assertTrue(UpdateRecovery(storage).current()!!.getBoolean("resolved"))
        storage.files[null] = previous.put("reason", "plan_expired").toString()
        val session = UpdateRecovery(storage)
        assertFalse(session.current()!!.getBoolean("resolved"))
        blocked { session.submit(planFor("d".repeat(32)), { owner }, { 1001L }, {}) { throw AssertionError("execute") } }
        assertEquals(0, storage.writes)
        val recovered = session.query(taskId, owner) { refusedBeforeStart() }
        assertTrue(recovered.record.getBoolean("resolved"))
        assertNotNull(UpdateProtocol.localRefusal(recovered.record))
    }

    @Test fun planFieldsAndHistoricalTargetMustBeTextEvenWhenJsonCouldCoerceThem() {
        for (field in listOf("project", "request_id", "plan_hash", "target")) {
            for (invalid in listOf(123, true, JSONObject.NULL)) {
                val answer = reply()
                answer.getJSONObject("plan").put(field, invalid)
                blocked { UpdateProtocol.plan(answer, "mihomo", owner, 1000) }
            }
        }
        for (invalid in listOf("", "bad target", 123, JSONObject.NULL))
            blocked { UpdateProtocol.updatedReceipt(saved(), bound("succeeded").put("target", invalid), false) }
        assertTrue(resolved(bound("succeeded").put("target", "1:1.26.3-1~stable")))
    }

    @Test fun strictJsonAllowsWhitespaceEscapesAndNamesInDifferentObjects() {
        val raw = """
            {
                "a": "same", "b": "same", "st\u0061tus": "succeeded",
                "nested": [{"x":true},{"x":false},null,-12.5e+2,0,{},[]],
                "escaped": "\"\\\/\b\f\n\r\t\u4e2d", "braces": "},[{\"x\":"
            }
        """.trimIndent()
        val parsed = UpdateJson.parse("\t\r\n $raw \r\n\t")
        assertEquals(parsed.getString("a"), parsed.getString("b"))
        assertEquals("succeeded", parsed.getString("status"))
        assertEquals("\"\\/\b\u000c\n\r\t中", parsed.getString("escaped"))
        val nested = parsed.getJSONArray("nested")
        assertTrue(nested.getJSONObject(0).getBoolean("x"))
        assertFalse(nested.getJSONObject(1).getBoolean("x"))
        assertEquals(-1250.0, nested.getDouble(3), 0.0)
        assertEquals(0, UpdateJson.parse(" {} ").length())
        assertTrue(resolved(UpdateJson.parse(" \r\n" + success() + "\t")))
    }

    @Test fun duplicateNamesAreRejectedEvenWhenEscapedNestedOrEqual() {
        for (raw in listOf(
            """{"status":"running","status":"succeeded"}""",
            """{"status":"succeeded","status":"succeeded"}""",
            """{"status":"running","st\u0061tus":"succeeded"}""",
            """{"\u0073tatus":true,"statu\u0073":false}""",
            """{"plan":{"asset":{"a/b":1,"a\/b":2}}}""",
            """{"array":[{"id":1,"\u0069d":2}]}""",
            """{"":false,"":true}"""
        )) blocked { UpdateJson.parse(raw) }
    }

    @Test fun onlyOneCompleteJsonObjectCanSupplyAnUpdateResult() {
        for (raw in listOf(
            "", "[]", "null", "{", success().toString() + "{}", " \n{} //comment", "{'status':'succeeded'}",
            "{status:\"succeeded\"}", "{\"status\":succeeded}", "{\"x\":true,}", "{\"x\":[1,]}",
            "{\"x\":\"\n\"}", "{\"x\":\"\\w\"}", "{\"x\":\"\\u24\"}", "{\"x\":TRUE}",
            "{\"x\":01}", "{\"x\":.1}", "{\"x\":1.}", "{\"x\":1e}", "{\"x\":NaN}",
            "{\"x\":/* comment */null}", "{\"x\"=1}", "{\"x\":1;\"y\":2}"
        )) blocked { UpdateJson.parse(raw) }
        blocked { UpdateJson.parse(success().toString() + "\u0000") }
        blocked { UpdateJson.parse(success().toString() + "\r\nextra") }
        fun nested(count: Int) = "{\"a\":" + "[".repeat(count) + "0" + "]".repeat(count) + "}"
        UpdateJson.parse(nested(63))
        blocked { UpdateJson.parse(nested(64)) }
    }

    @Test fun corruptLocalRecordsAndPlanCannotAuthorizeAnotherSubmission() {
        val closed = currentReceipt().put("resolved", true).toString()
        val malformed = "{\"resolv\\u0065d\":false," + closed.drop(1)
        for (key in listOf(null, taskId)) {
            val storage = Memory()
            storage.files[null] = closed
            storage.files[taskId] = closed
            storage.files[key] = malformed
            val snapshot = storage.files.toMap()
            val recovery = UpdateRecovery(storage)
            blocked { recovery.current() }
            blocked { recovery.submit(planFor("d".repeat(32)), { owner }, { 1001L }, {}) { throw AssertionError("execute") } }
            assertEquals(snapshot, storage.files)
            assertEquals(0, storage.writes)
        }
        val plan = planFor()
        val duplicate = "{\"expires\":1000," + plan.raw.drop(1)
        blocked { UpdateProtocol.confirm(plan.copy(raw = duplicate), owner, 1001L) }
        blocked { UpdateProtocol.confirm(plan.copy(raw = plan.raw + "{}"), owner, 1001L) }
    }

    @Test fun invalidExecuteAndQueryResponsesPreserveTheOriginalRequestAcrossRestart() {
        val ok = success().toString()
        for (malformed in listOf(
            "{\"status\":\"running\"," + ok.drop(1),
            "{\"st\\u0061tus\":\"running\"," + ok.drop(1),
            ok + "{\"status\":\"running\"}",
            ok.replace("\"succeeded\"", "succeeded")
        )) {
            val storage = Memory()
            var executes = 0
            var queries = 0
            blocked {
                UpdateRecovery(storage).submit(planFor(), { owner }, { 1001L }, {}) {
                    assertEquals("execute", it.getString("action"))
                    executes++
                    UpdateJson.parse(malformed)
                }
            }
            val snapshot = storage.files.toMap()
            blocked {
                UpdateRecovery(storage).query(taskId, owner) {
                    assertEquals("result", it.getString("action"))
                    assertEquals(taskId, it.getString("request_id"))
                    queries++
                    UpdateJson.parse(malformed)
                }
            }
            val restored = UpdateRecovery(storage)
            val saved = restored.current()!!
            assertEquals(taskId, saved.getString("request_id"))
            assertFalse(saved.getBoolean("resolved"))
            blocked { restored.submit(planFor("d".repeat(32)), { owner }, { 1001L }, {}) { throw AssertionError("execute") } }
            assertEquals(snapshot, storage.files)
            assertTrue(restored.query(taskId, owner) {
                assertEquals("result", it.getString("action"))
                assertEquals(taskId, it.getString("request_id"))
                queries++
                UpdateJson.parse(ok)
            }.record.getBoolean("resolved"))
            assertEquals(1, executes)
            assertEquals(2, queries)
        }
    }
}
