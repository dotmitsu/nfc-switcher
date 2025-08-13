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
    private val settleWindowMs = 3000L   // окно, когда игнорим «скачки» против заявки
    private val requestTimeoutMs = 7000L // страховка: сколько максимум держим заявку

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
                    // Если мы только что просили ON — игнорируем кратковременный OFF
                    if (want == true && now - requestTs < settleWindowMs) return
                    showFinal(false)
                    // Сбрасываем заявку, если она была на OFF или по таймауту
                    if (want != true) clearRequest()
                }
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        registerReceiver(nfcReceiver, IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED))
        // Если есть активная «заявка», не затираем промежуточный статус финальным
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

        // Запоминаем «заявку» и показываем промежуточное состояние
        requestedState = target
        requestTs = System.currentTimeMillis()
        showIntermediate(target)

        // Переключаем в фоне (оставляю твой рабочий стек команд)
        Thread {
            setNfcFlag(target)
            runProc(arrayOf("cmd", "nfc", if (target) "enable" else "disable"))
            runProc(arrayOf("/system/bin/cmd", "nfc", if (target) "enable" else "disable"))
            runShell("svc nfc " + (if (target) "enable" else "disable"))
            // Далее ждём системные broadcasts — они выставят финальный статус.
        }.start()
    }

    // ---- UI helpers ----
    private fun showIntermediate(targetOn: Boolean) {
        qsTile.state = Tile.STATE_UNAVAILABLE
        qsTile.label = if (targetOn) "Активация…" else "Отключение…"
        qsTile.updateTile()
    }

    private fun showFinal(isOn: Boolean) {
        qsTile.state = if (isOn) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        qsTile.label = if (isOn) "Активно" else "Неактивно"
        qsTile.updateTile()
    }

    private fun clearRequest() {
        requestedState = null
        requestTs = 0L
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
