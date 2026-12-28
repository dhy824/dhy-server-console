package cn.zzmllk.amadeus.updates

import android.app.Application
import android.util.AtomicFile
import android.util.Base64
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cn.zzmllk.amadeus.data.ActiveServerConnection
import cn.zzmllk.amadeus.data.ActiveServerStore
import cn.zzmllk.amadeus.data.ServerService
import cn.zzmllk.amadeus.ssh.SshEngine
import cn.zzmllk.amadeus.ssh.connectionIdentity
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject

class UpdatesViewModel(application: Application) : AndroidViewModel(application) {
    private val servers = ActiveServerStore(application)
    private val receipts = File(application.noBackupFilesDir, "project-update-receipts")
    private val last = AtomicFile(File(application.noBackupFilesDir, "last-project-update.json"))
    private val mutableItems = MutableStateFlow(UpdateProtocol.catalog())
    val items = mutableItems.asStateFlow()
    private val mutableBusy = MutableStateFlow(false)
    val busy = mutableBusy.asStateFlow()
    private val mutablePlan = MutableStateFlow<UpdatePlan?>(null)
    val plan = mutablePlan.asStateFlow()
    private val mutableMessage = MutableStateFlow("检查会通过已信任的 SSH 查询服务器版本与官方 GitHub；不会安装更新。")
    val message = mutableMessage.asStateFlow()
    private val mutablePending = MutableStateFlow(true)
    val pending = mutablePending.asStateFlow()
    private val mutableRequestId = MutableStateFlow<String?>(null)
    val requestId = mutableRequestId.asStateFlow()
    private var visibleIdentity: String? = null
    private val recovery = UpdateRecovery(object : UpdateStorage {
        private fun file(id: String?): AtomicFile {
            if (id == null) return last
            check(Regex("[0-9a-f]{32}").matches(id))
            return AtomicFile(File(receipts, "$id.json"))
        }

        override fun read(id: String?): String? {
            val source = file(id)
            if (!source.baseFile.exists() && !File(source.baseFile.path + ".bak").exists()) return null
            val bytes = source.readFully()
            return bytes.toString(Charsets.UTF_8).also { check(it.toByteArray(Charsets.UTF_8).contentEquals(bytes)) }
        }

        override fun historyIds(): Set<String> {
            if (!receipts.exists()) return emptySet()
            return checkNotNull(receipts.list()).mapNotNull {
                val name = it.removeSuffix(".bak")
                if (name.endsWith(".json")) name.removeSuffix(".json") else null
            }.toSet()
        }

        override fun write(id: String?, text: String) {
            if (id != null) check(receipts.isDirectory || receipts.mkdirs())
            val target = file(id)
            val stream = target.startWrite()
            try { stream.write(text.toByteArray(Charsets.UTF_8)); target.finishWrite(stream) }
            catch (error: Exception) { target.failWrite(stream); throw error }
        }
    })

    private fun displayRecord(saved: JSONObject?) {
        mutableRequestId.value = saved?.getString("request_id")
        mutablePending.value = saved?.getBoolean("resolved") == false
    }

    private suspend fun reload(): JSONObject? = try {
        runInterruptible(Dispatchers.IO) { recovery.current() }.also { displayRecord(it) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        mutablePending.value = true
        mutableRequestId.value = null
        error("本机任务回执无法核实，已阻止新升级。请由维护端核对原任务，勿清除应用数据。")
    }

    fun refreshConnection() = action {
        val previous = mutableRequestId.value
        val saved = reload()
        val active = identity(servers.current())
        if (visibleIdentity != active || previous != mutableRequestId.value) {
            mutableItems.value = UpdateProtocol.catalog()
            if (mutablePlan.value?.identity != active) mutablePlan.value = null
            visibleIdentity = active
            mutableMessage.value = when {
                saved == null -> "检查仅读取版本信息，不会安装更新。"
                saved.getString("identity") != active -> "上次任务属于其他连接，请恢复原连接后按原编号核对。"
                else -> UpdateProtocol.localRefusal(saved) ?: "已恢复本机任务编号，可查询服务器结果。"
            }
        }
    }

    private fun now() = System.currentTimeMillis() / 1000
    private fun identity(connection: ActiveServerConnection) = connectionIdentity(connection.config, connection.keyRevision)
    private fun snapshot(): ActiveServerConnection = servers.current().also {
        check(it.supports(ServerService.UPDATES)) { "当前服务器未配置项目更新。" }
        check(it.hasKey && it.config.hasTrustedHost) { "请先为当前服务器配置 SSH 私钥并核对主机指纹。" }
    }
    private fun unchanged(expected: String) {
        check(identity(servers.current()) == expected) { "当前服务器或私钥已变化；请切回原服务器查询，或重新检查。" }
    }
    private fun exchange(connection: ActiveServerConnection, expected: String, payload: JSONObject): JSONObject {
        if (Thread.currentThread().isInterrupted) throw CancellationException()
        unchanged(expected)
        val privateKey = servers.readKey(connection)
        return try { UpdateJson.parse(SshEngine.projectUpdateRequest(connection.config, privateKey, payload.toString())) }
        finally { privateKey.fill(0) }
    }
    private suspend fun request(connection: ActiveServerConnection, expected: String, payload: JSONObject) =
        runInterruptible(Dispatchers.IO) { exchange(connection, expected, payload) }
    private fun action(block: suspend () -> Unit) {
        if (mutableBusy.value) return
        mutableBusy.value = true
        viewModelScope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                mutableMessage.value = (if (error is IllegalStateException) error.message else null)
                    ?: "连接或响应校验失败，请检查 SSH、网络及服务器组件；已提交任务请查询原编号。"
            } finally { mutableBusy.value = false }
        }
    }

    fun checkVersions() = action {
        mutablePlan.value = null
        val connection = snapshot()
        val expected = identity(connection)
        mutableItems.value = UpdateProtocol.catalog()
        mutableMessage.value = "正在读取服务器版本与官方发布信息……"
        var inventoryError = false
        val inventory = try {
            runInterruptible(Dispatchers.IO) {
                unchanged(expected)
                val script = getApplication<Application>().assets.open("update_probe.py").use { it.readBytes() }
                val encoded = Base64.encodeToString(script, Base64.NO_WRAP)
                val privateKey = servers.readKey(connection)
                try {
                    JSONObject(SshEngine.runCommand(connection.config, privateKey, "python3 -c \"import base64;exec(base64.b64decode('$encoded'))\""))
                } finally { privateKey.fill(0) }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { inventoryError = true; JSONObject() }
        for ((index, project) in UpdateProtocol.catalog().withIndex()) {
            unchanged(expected)
            if (!UpdateProtocol.canCheckRelease(project.id)) continue
            var item = project.copy(installed = inventory.optString(project.id).ifBlank { "读取失败/未安装" },
                notes = if (inventoryError) "服务器版本读取失败。\n" else "")
            if (item.id == "nginx") item = item.copy(notes = item.notes + "APT 已安装：${inventory.optString("nginx_package")}；本地索引候选：${inventory.optString("nginx_candidate")}。未刷新索引，不能据此判定没有安全更新。")
            item = try {
                val reply = request(connection, expected, JSONObject().put("action", "release").put("project", item.id))
                check(reply.optString("status") == "ok")
                UpdateProtocol.release(item, reply.get("data"))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { item.copy(status = "上游查询失败或响应无法核验", notes = item.notes + "\n请检查网络、GitHub 限流与服务器更新组件，也可打开官方发布页。") }
            unchanged(expected)
            mutableItems.value = mutableItems.value.toMutableList().also { it[index] = item }
        }
        mutableMessage.value = "检查结束：${java.text.DateFormat.getDateTimeInstance().format(java.util.Date())}。版本信息仅代表本次检查。"
    }

    fun prepare(project: String) = action {
        check(UpdateProtocol.canUpgrade(project)) { "此项目仅支持查看。" }
        check(reload()?.getBoolean("resolved") != false) { "请先查询并核对上一项升级结果。" }
        mutablePlan.value = null
        val connection = snapshot()
        val expected = identity(connection)
        mutableMessage.value = "正在检查服务、配置及目标版本，生成升级计划……"
        val inspected = request(connection, expected, JSONObject().put("action", "inspect").put("project", project))
        check(inspected.optString("status") == "ok") { UpdateProtocol.describe(inspected) }
        val reply = request(connection, expected, JSONObject().put("action", "plan").put("project", project))
        unchanged(expected)
        mutablePlan.value = UpdateProtocol.plan(reply, project, expected, now())
        mutableMessage.value = "计划已生成，确认后仅升级选中的项目。"
    }

    fun dismissPlan() { mutablePlan.value = null }

    private suspend fun reconcile(operation: () -> UpdateObservation) {
        val result = try {
            runInterruptible(Dispatchers.IO) { operation() }
        } finally {
            // Also refresh after a lost response or a failed persistence step.
            reload()
        }
        mutableMessage.value = result.messageFor(identity(servers.current()), mutableRequestId.value)
    }

    fun confirm() {
        val selected = mutablePlan.value ?: return
        if (mutableBusy.value) return
        mutablePlan.value = null // consume this confirmation; repeated taps cannot dispatch it twice
        action {
            check(!mutablePending.value) { "上一项升级尚未核对。" }
            val connection = snapshot()
            check(identity(connection) == selected.identity) { "连接已变化，请重新准备计划。" }
            reconcile {
                recovery.submit(selected, { identity(servers.current()) }, ::now, { saved ->
                    displayRecord(saved)
                    mutableMessage.value = "正在提交任务，断线后请按原编号查询。"
                }) { exchange(connection, selected.identity, it) }
            }
        }
    }

    fun query() = action {
        val id = mutableRequestId.value
        val connection = snapshot()
        val expected = identity(connection)
        reconcile {
            recovery.query(id, expected) { exchange(connection, expected, it) }
        }
    }
}
