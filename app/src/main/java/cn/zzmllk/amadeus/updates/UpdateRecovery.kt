package cn.zzmllk.amadeus.updates

import org.json.JSONObject

/** null is the last pointer. History is keyed by the original request id. */
internal interface UpdateStorage {
    fun read(id: String?): String?
    fun write(id: String?, text: String)
    fun historyIds(): Set<String>
}

internal data class UpdateObservation(val record: JSONObject, val message: String) {
    fun messageFor(identity: String, displayedId: String?): String {
        check(record.getString("identity") == identity && record.getString("request_id") == displayedId) {
            "连接或本机任务已变化，请返回原连接按原编号核实。"
        }
        return message
    }
}

/** No Android dependencies. Only submit() can issue execute, after durable reservation. */
internal class UpdateRecovery(private val storage: UpdateStorage) {
    // Activity instances in this app's single process share the same private files.
    // Never hold the monitor across SSH.
    private companion object { val gate = Any() }

    private fun load(id: String?): JSONObject? = storage.read(id)?.let { raw ->
        UpdateProtocol.readReceipt(UpdateJson.parse(raw)).also {
            check(id == null || it.getString("request_id") == id)
        }
    }

    private fun matches(left: JSONObject, right: JSONObject) =
        listOf("request_id", "plan_hash", "identity", "project", "target").all { left.opt(it) == right.opt(it) }

    fun current(): JSONObject? = synchronized(gate) {
        val head = load(null)
        if (head != null) {
            val copy = load(head.getString("request_id")) ?: return@synchronized head
            check(matches(head, copy)) { "最近任务与历史记录不一致，请核对原编号。" }
            // A reply write can stop between the two copies. Never use an older
            // closed pointer to release an outstanding history entry.
            if (!copy.getBoolean("resolved") || UpdateProtocol.localRefusal(copy) != null) copy else head
        } else {
            // Older releases wrote history first. An isolated pending copy can
            // be queried, but neither proves dispatch nor authorizes another one.
            var orphan: JSONObject? = null
            for (id in storage.historyIds()) {
                check(Regex("[0-9a-f]{32}").matches(id))
                val entry = checkNotNull(load(id))
                if (!entry.getBoolean("resolved")) {
                    check(orphan == null) { "多份待核任务缺少最近记录，请由维护端核对。" }
                    orphan = entry
                }
            }
            orphan
        }
    }

    private fun save(record: JSONObject) {
        val text = record.toString()
        for (id in listOf(record.getString("request_id"), null)) {
            storage.write(id, text)
            check(storage.read(id) == text) { "本机升级回执未保存，请核对存储空间和原任务。" }
        }
    }

    fun submit(
        plan: UpdatePlan, identity: () -> String, now: () -> Long,
        reserved: (JSONObject) -> Unit, send: (JSONObject) -> JSONObject
    ): UpdateObservation {
        val saved = synchronized(gate) {
            UpdateProtocol.confirm(plan, identity(), now())
            val previous = current()
            check(previous?.getBoolean("resolved") != false) { "请先核对原升级任务。" }
            check(previous?.getString("request_id") != plan.requestId && storage.read(plan.requestId) == null) {
                "该编号已使用，请按原编号核对。"
            }
            val record = JSONObject().put("request_id", plan.requestId).put("plan_hash", plan.hash)
                .put("identity", plan.identity).put("project", plan.project).put("target", plan.target)
                .put("resolved", false)
            save(UpdateProtocol.readReceipt(record))
            record
        }
        reserved(saved)
        UpdateProtocol.confirm(plan, identity(), now())
        val request = JSONObject().put("action", "execute").put("plan", UpdateJson.parse(plan.raw))
        return observe(saved, send(request), direct = true)
    }

    fun query(displayedId: String?, identity: String, send: (JSONObject) -> JSONObject): UpdateObservation {
        val saved = current() ?: error("尚无已提交的升级任务。")
        check(saved.getString("request_id") == displayedId) { "最近任务已变化，请重新核对编号。" }
        check(saved.getString("identity") == identity) { "请恢复原连接后按原编号查询。" }
        UpdateProtocol.localRefusal(saved)?.let { return UpdateObservation(saved, it) }
        val request = JSONObject().put("action", "result").put("request_id", saved.getString("request_id"))
        return observe(saved, send(request), direct = false)
    }

    private fun observe(saved: JSONObject, reply: JSONObject, direct: Boolean): UpdateObservation = synchronized(gate) {
        val latest = current()
        check(latest != null && matches(latest, saved) && latest.opt("resolved") == saved.opt("resolved")) {
            "本机任务记录已变化，请核对原编号。"
        }
        val next = UpdateProtocol.updatedReceipt(saved, reply, direct)
        val message = UpdateProtocol.receiptMessage(next, reply)
        // Rechecking a closed task is read-only. A late not_found cannot
        // resurrect it, nor can an older response replace a newer request.
        if (latest.getBoolean("resolved")) return@synchronized UpdateObservation(latest, message)
        if (next.getBoolean("resolved")) save(next)
        UpdateObservation(next, message)
    }
}
