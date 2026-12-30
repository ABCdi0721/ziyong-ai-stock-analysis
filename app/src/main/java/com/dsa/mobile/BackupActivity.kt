package com.dsa.mobile

import android.net.Uri
import android.os.Bundle
import android.app.AlertDialog
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.dsa.mobile.databinding.ActivityBackupBinding
import org.json.JSONObject

/** v2.12.15：WebDAV 备份与恢复页（数据源 / 新闻检索 / AI 模型配置与基础设置）；v2.12.87 起补充本地文件导出 / 恢复 */
class BackupActivity : BaseActivity() {

    private lateinit var binding: ActivityBackupBinding

    /** 导出备份：系统文件选择器创建一个 JSON 文件 */
    private val createBackupDoc = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? -> if (uri != null) exportToUri(uri) }

    /** 从本地文件恢复：系统选择器打开一个 JSON 备份 */
    private val openBackupDoc = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? -> if (uri != null) importFromUri(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBackupBinding.inflate(layoutInflater)
        setContentView(binding.root)

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setDisplayShowCustomEnabled(false)
        supportActionBar?.setDisplayShowTitleEnabled(true)
        supportActionBar?.title = "备份与恢复"

        binding.etUrl.setText(Prefs.webdavUrl(this))
        binding.etUser.setText(Prefs.webdavUser(this))
        binding.etPass.setText(Prefs.webdavPass(this))
        binding.etFolder.setText(Prefs.webdavFolder(this))
        binding.etDevice.setText(
            Prefs.webdavDevice(this).ifBlank { android.os.Build.MODEL ?: "" }
        )

        binding.btnTest.setOnClickListener { runTest() }
        binding.btnBackup.setOnClickListener { runBackup() }
        binding.btnRestore.setOnClickListener { runRestore() }
        binding.btnLocalBackup.setOnClickListener {
            createBackupDoc.launch(WebDav.backupFileName())
        }
        binding.btnLocalRestore.setOnClickListener {
            openBackupDoc.launch(arrayOf("application/json", "text/plain", "*/*"))
        }
    }

    private fun readForm(): WebDavForm {
        return WebDavForm(
            url = binding.etUrl.text.toString(),
            user = binding.etUser.text.toString(),
            pass = binding.etPass.text.toString(),
            folder = binding.etFolder.text.toString(),
            device = binding.etDevice.text.toString()
        )
    }

    private fun saveForm(form: WebDavForm) {
        Prefs.saveWebDav(this, form.url, form.user, form.pass, form.folder, form.device)
    }

    private fun setBusy(busy: Boolean, status: String) {
        binding.btnTest.isEnabled = !busy
        binding.btnBackup.isEnabled = !busy
        binding.btnRestore.isEnabled = !busy
        binding.tvStatus.text = status
    }

    private fun runTest() {
        val form = readForm()
        saveForm(form)
        setBusy(true, "正在测试连接…")
        Thread {
            val r = WebDav.test(form.url, form.user, form.pass, form.folder)
            runOnUiThread {
                setBusy(false, r.message)
                Toast.makeText(this, r.message, Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun runBackup() {
        val form = readForm()
        saveForm(form)
        setBusy(true, "正在备份到云端…")
        Thread {
            val body = Prefs.exportBackup(this).toString()
            val fileName = WebDav.backupFileName()
            val r = WebDav.upload(form.url, form.user, form.pass, form.folder, fileName, body)
            runOnUiThread {
                setBusy(false, r.message)
                Toast.makeText(this, r.message, Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun runRestore() {
        val form = readForm()
        saveForm(form)
        setBusy(true, "正在从云端读取备份…")
        Thread {
            val backups = WebDav.listBackups(form.url, form.user, form.pass, form.folder)
            if (backups.isEmpty()) {
                runOnUiThread { setBusy(false, "暂无云端备份，请先完成一次备份") }
                return@Thread
            }
            val latest = backups.first()
            val text = WebDav.download(form.url, form.user, form.pass, form.folder, latest)
            if (!WebDav.isValidBackup(text)) {
                runOnUiThread { setBusy(false, "备份内容暂不可用，请稍后重试") }
                return@Thread
            }
            val root = JSONObject(text!!)
            runOnUiThread {
                setBusy(false, "备份已下载，请选择恢复方式")
                askRestoreMode(root)
            }
        }.start()
    }

    private fun setLocalBusy(busy: Boolean, status: String) {
        binding.btnLocalBackup.isEnabled = !busy
        binding.btnLocalRestore.isEnabled = !busy
        binding.tvLocalStatus.text = status
    }

    /** 把当前全部设置与业务数据导出到用户选择的本地文件 */
    private fun exportToUri(uri: Uri) {
        setLocalBusy(true, "正在导出备份文件…")
        Thread {
            try {
                val body = Prefs.exportBackup(this).toString()
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(body.toByteArray())
                }
                runOnUiThread {
                    setLocalBusy(false, "备份文件已导出，可保存到手机或传输到其他设备")
                    Toast.makeText(this, "导出完成", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread { setLocalBusy(false, "导出失败：${e.message ?: "未知错误"}") }
            }
        }.start()
    }

    /** 从用户选择的本地备份文件还原设置与业务数据 */
    private fun importFromUri(uri: Uri) {
        setLocalBusy(true, "正在读取备份文件…")
        Thread {
            try {
                val text = contentResolver.openInputStream(uri)?.bufferedReader().use { it?.readText() }
                if (!WebDav.isValidBackup(text)) {
                    runOnUiThread { setLocalBusy(false, "备份文件不是本应用导出的合法备份，请重新选择") }
                    return@Thread
                }
                val root = JSONObject(text!!)
                val app = root.optJSONObject("meta")?.optString("app", "")
                if (app?.isNotBlank() == true && app != "com.dsa.mobile") {
                    runOnUiThread { setLocalBusy(false, "备份文件与本应用不匹配，已取消还原") }
                    return@Thread
                }
                runOnUiThread { askRestoreMode(root) }
            } catch (e: Exception) {
                runOnUiThread { setLocalBusy(false, "恢复失败：${e.message ?: "未知错误"}") }
            }
        }.start()
    }

    /** v2.12.101：恢复前选择「覆盖」或「合并」 */
    private fun askRestoreMode(root: JSONObject) {
        AlertDialog.Builder(this)
            .setTitle("选择恢复方式")
            .setMessage(
                "覆盖恢复：先清空本机现有数据再完整还原，结果与备份时完全一致（换机推荐）。\n\n" +
                    "合并恢复：只写入备份中有的项，本机多出的数据（例如备份里没有的持仓记录）会保留。"
            )
            .setPositiveButton("覆盖恢复") { _, _ -> doRestore(root, true) }
            .setNegativeButton("合并恢复") { _, _ -> doRestore(root, false) }
            .setNeutralButton("取消") { _, _ -> setRestoring(false, "已取消恢复") }
            .show()
    }

    /** 恢复期间同时锁住云端与本地两组按钮，避免并发操作 */
    private fun setRestoring(busy: Boolean, status: String) {
        setBusy(busy, status)
        setLocalBusy(busy, status)
    }

    private fun doRestore(root: JSONObject, overwrite: Boolean) {
        setRestoring(true, if (overwrite) "正在覆盖恢复…" else "正在合并恢复…")
        Thread {
            val r = Prefs.restoreBackup(this, root, overwrite)
            val cleanHint = if (r.removed > 0) "，清理 ${r.removed} 项本机多余数据" else ""
            runOnUiThread {
                setRestoring(false, "已还原 ${r.restored} 项设置$cleanHint，部分项返回后生效")
                Toast.makeText(this, "恢复完成", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        // 固定本页标题，覆盖基类按自定义标签设置的标题
        supportActionBar?.title = "备份与恢复"
    }

    private data class WebDavForm(
        val url: String, val user: String, val pass: String,
        val folder: String, val device: String
    )
}
