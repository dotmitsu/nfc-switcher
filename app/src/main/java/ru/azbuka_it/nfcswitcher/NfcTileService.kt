package ru.azbuka_it.nfcswitcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.nfc.NfcAdapter
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import java.io.BufferedReader

class NfcTileService : TileService() {

    // Активный запрос пользователя: true = хотим ON, false = хотим OFF
    @Volatile private var requestedState: Boolean? = null
    @Volatile private var requestTs: Long = 0L

    // Тонкая настройка UX
    private val settleWindowMs = 800L    // игнорируем краткий OFF сразу после запроса ON
    private val requestTimeoutMs = 8000L // максимум, сколько держим "заявку" на переключение

    private val nfcReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != NfcAdapter.ACTION_ADAPTER_STATE_CHANGED) return
            val now = System.currentTimeMillis()
            val want = requestedState
            val state = intent.getIntExtra(NfcAdapter.EXTRA_ADAPTER_STATE, NfcAdapter.STATE_OFF)

            // Если слишком долго висит «заявка» — сбросим её
            if (want != null && now - requestTs > requestTimeoutMs) {
                requestedState = null
            }

            when (state) {
                NfcAdapter.STATE_TURNING_ON  -> showIntermediate(true)
                NfcAdapter.STATE_TURNING_OFF -> showIntermediate(false)
                NfcAdapter.STATE_ON -> {
                    showFinal(true)
                    clearRequest()
                }
                NfcAdapter.STATE_OFF -> {
                    if (want == true && now - requestTs < settleWindowMs) return
                    showFinal(false)
                    if (want != true) clearRequest()
                }
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        registerReceiver(nfcReceiver, IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED))
        val want = requestedState
        if (want != null) {
            showIntermediate(want)
        } else {
            val adapter = NfcAdapter.getDefaultAdapter(this)
            showFinal(adapter?.isEnabled == true)
        }
    }

    override fun onStopListening() {
        super.onStopListening()
        try { unregisterReceiver(nfcReceiver) } catch (_: Exception) {}
    }

    override fun onClick() {
        val adapter = NfcAdapter.getDefaultAdapter(this)
        val current = adapter?.isEnabled == true
        val target = !current

        // Запоминаем «заявку» и показываем промежуточное состояние сразу
        requestedState = target
        requestTs = System.currentTimeMillis()
        showIntermediate(target)

        // Переключаем в фоне: последовательность попыток с ранним выходом + быстрый опрос состояния
        Thread {
            val ok = toggleNfcRobust(target)

            // Быстрый опрос состояния, чтобы не ждать broadcast
            waitForNfcState(target, timeoutMs = 1500L, stepMs = 100L)

            val isOnNow = NfcAdapter.getDefaultAdapter(this)?.isEnabled == true
            showFinal(isOnNow)
            if (requestedState != null && isOnNow == target) clearRequest()

            // Если совсем не получилось (ни одна команда не сработала), сбрасываем «заявку»
            if (!ok && requestedState != null && isOnNow != target) {
                clearRequest()
            }
        }.start()
    }

    // ---- Надёжное переключение: пробуем разные механизмы до успеха ----
    private fun toggleNfcRobust(enable: Boolean): Boolean {
        val want = if (enable) "enable" else "disable"

        // 1) Сначала svc — на Xperia это работает
        if (runAndCheckShell("svc nfc $want", enable)) return true

        // 2) Затем /system/bin/cmd — часто нужен на части Sony/Pixel
        if (runAndCheck(arrayOf("/system/bin/cmd", "nfc", want), enable)) return true

        // 3) Обычный cmd — универсальный запасной вариант
        if (runAndCheck(arrayOf("cmd", "nfc", want), enable)) return true

        // 4) Последний шанс: подкрутить флаг и дать системе миг
        setNfcFlag(enable)
        try { Thread.sleep(120) } catch (_: InterruptedException) {}

        // После флага попробуем самые вероятные пути ещё раз
        if (runAndCheckShell("svc nfc $want", enable)) return true
        if (runAndCheck(arrayOf("/system/bin/cmd", "nfc", want), enable)) return true
        if (runAndCheck(arrayOf("cmd", "nfc", want), enable)) return true

        return false
    }


    private fun runAndCheck(args: Array<String>, expectEnabled: Boolean): Boolean {
        runProc(args)
        // короткая проверка сразу после команды
        val nowOn = NfcAdapter.getDefaultAdapter(this)?.isEnabled == true
        return nowOn == expectEnabled
    }

    private fun runAndCheckShell(cmd: String, expectEnabled: Boolean): Boolean {
        runShell(cmd)
        val nowOn = NfcAdapter.getDefaultAdapter(this)?.isEnabled == true
        return nowOn == expectEnabled
    }

    // ---- UI helpers ----
    private fun showIntermediate(targetOn: Boolean) {
        setTileUi(
            label = "NFC",
            subtitle = if (targetOn) "Активация…" else "Отключение…",
            state = Tile.STATE_UNAVAILABLE
        )
    }

    private fun showFinal(isOn: Boolean) {
        setTileUi(
            label = "NFC",
            subtitle = if (isOn) "Вкл." else "Откл.",
            state = if (isOn) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        )
    }

    /** Единая точка обновления плитки: заголовок, подзаголовок и состояние */
    private fun setTileUi(label: CharSequence, subtitle: CharSequence?, state: Int) {
        val tile = qsTile ?: return
        tile.state = state
        tile.label = label
        tile.subtitle = subtitle
        tile.updateTile()
    }


    private fun clearRequest() {
        requestedState = null
        requestTs = 0L
    }

    // ---- Ожидание изменения состояния по факту ----
    private fun waitForNfcState(wantOn: Boolean, timeoutMs: Long, stepMs: Long) {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            val nowOn = NfcAdapter.getDefaultAdapter(this)?.isEnabled == true
            if (nowOn == wantOn) return
            try { Thread.sleep(stepMs) } catch (_: InterruptedException) {}
        }
    }

    // ---- низкоуровневые вызовы ----
    private fun setNfcFlag(enable: Boolean) {
        try { Settings.Global.putInt(contentResolver, "nfc_on", if (enable) 1 else 0) } catch (_: Throwable) {}
    }

    private fun runProc(args: Array<String>) {
        try { ProcessBuilder(*args).redirectErrorStream(true).start().waitFor() } catch (_: Throwable) {}
    }

    private fun runShell(command: String) {
        try {
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
            p.inputStream.bufferedReader().use(BufferedReader::readText)
            p.errorStream.bufferedReader().use(BufferedReader::readText)
            p.waitFor()
        } catch (_: Throwable) {}
    }
}
