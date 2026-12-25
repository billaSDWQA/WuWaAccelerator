package com.example.perfsdkprobe

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private val worker = Executors.newSingleThreadExecutor()
    private val gpuDir = "/sys/class/devfreq/10e00000.sgpu"
    private val moduleDir = "/data/adb/modules/a55_gpu_sysfs_access"
    private val target = 1025000
    @Volatile private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 20)
        }
        root.addView(TextView(this).apply {
            text = "A55 GPU Accelerator"
            textSize = 24f
        })
        root.addView(TextView(this).apply {
            text = "Xclipse 530 | Prototype 1.3"
            textSize = 14f
        })
        status = TextView(this).apply {
            text = "按「檢查 Root / GPU」讀取裝置狀態"
            textSize = 15f
            setPadding(0, 16, 0, 16)
        }
        root.addView(status)
        addButton(root, "檢查 Root / GPU 狀態") { refreshStatus() }
        addButton(root, "啟動 GPU Boost（最低 1025 MHz）") { setBoost(true) }
        addButton(root, "關閉 GPU Boost（還原原始值）") { setBoost(false) }
        addButton(root, "開啟鳴潮") {
            val intent = packageManager.getLaunchIntentForPackage("com.kurogame.wutheringwaves.samsung")
                ?: packageManager.getLaunchIntentForPackage("com.kurogame.wutheringwaves.global")
            if (intent != null) startActivity(intent) else appendLog("找不到鳴潮套件")
        }
        root.addView(TextView(this).apply {
            text = "執行日誌"
            textSize = 17f
            setPadding(0, 12, 0, 6)
        })
        logView = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
        }
        root.addView(ScrollView(this).apply { addView(logView) },
            LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        appendLog("控制方式：KernelSU Root + GPU devfreq min_freq。")
        appendLog("不修改 max_freq、Governor、GOS 或溫控；不會自動常駐鎖頻。")
    }

    private fun addButton(parent: LinearLayout, label: String, action: () -> Unit) {
        parent.addView(Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 8 })
    }

    private fun appendLog(message: String) {
        if (::logView.isInitialized) logView.append(message + "\n")
    }

    private fun runRoot(command: String): Pair<Int, String> {
        val process = ProcessBuilder("/system/bin/su", "-c", command)
            .redirectErrorStream(true).start()
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return -1 to "Root 指令逾時"
        }
        val output = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }
        return process.exitValue() to output.trim()
    }

    private fun execute(label: String, command: String, after: ((Int, String) -> Unit)? = null) {
        if (busy) {
            appendLog("已有操作執行中，請稍候。")
            return
        }
        busy = true
        status.text = label + "..."
        worker.execute {
            var result: Pair<Int, String>
            try {
                result = runRoot(command)
            } catch (t: Throwable) {
                result = -2 to (t.javaClass.simpleName + ": " + t.message)
            }
            runOnUiThread {
                busy = false
                val (code, output) = result
                appendLog(label + " [exit=" + code + "] " + output)
                after?.invoke(code, output)
                if (after == null) status.text = if (code == 0) output else "操作失敗：\n" + output
            }
        }
    }

    private fun refreshStatus() {
        val command = """
            echo ROOT_UID=$(id -u)
            echo SELINUX=$(getenforce)
            echo GPU_MIN=$(cat $gpuDir/min_freq)
            echo GPU_MAX=$(cat $gpuDir/max_freq)
            echo GPU_CUR=$(cat $gpuDir/cur_freq)
            echo GPU_GOV=$(cat $gpuDir/governor)
            echo GPU_LEVELS=$(cat $gpuDir/available_frequencies)
            if [ -f $moduleDir/boost.active ]; then echo BOOST_STATE=ON; else echo BOOST_STATE=OFF; fi
        """.trimIndent()
        execute("讀取狀態", command)
    }

    private fun setBoost(enable: Boolean) {
        val desired = if (enable) "啟動" else "關閉"
        val already = if (enable) "BOOST_ALREADY_ON" else "BOOST_ALREADY_OFF"
        val command = if (enable) {
            """
            test -x $moduleDir/action.sh || { echo MODULE_ACTION_MISSING; exit 20; }
            if [ "$(cat $gpuDir/min_freq)" -ge $target ] && [ -f $moduleDir/boost.active ]; then
              echo $already
            else
              $moduleDir/action.sh
            fi
            """.trimIndent()
        } else {
            """
            test -x $moduleDir/action.sh || { echo MODULE_ACTION_MISSING; exit 20; }
            if [ "$(cat $gpuDir/min_freq)" -lt $target ] && [ ! -f $moduleDir/boost.active ]; then
              echo $already
            else
              $moduleDir/action.sh
            fi
            """.trimIndent()
        }
        execute(desired + " GPU Boost", command) { code, output ->
            if (code == 0) refreshStatus()
            else status.text = desired + "失敗（exit=" + code + "）\n" + output
        }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }
}
