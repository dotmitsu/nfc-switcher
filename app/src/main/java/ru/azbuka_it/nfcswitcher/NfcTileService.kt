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
    @Volatile private var busy: Boolean = false // антидребезг, чтобы не сломать полушторку

    // Тонкая настройка UX
    private val settleWindowMs = 800L    // «окно стабилизации», пока держим UNAVAILABLE после тапа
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
                busy = false
            }

            when (state) {
                NfcAdapter.STATE_TURNING_ON  -> showIntermediate(true)
                NfcAdapter.STATE_TURNING_OFF -> showIntermediate(false)

                NfcAdapter.STATE_ON -> {
                    // Если хотели ON, то в «окно стабилизации» продолжаем держать UNAVAILABLE
                    if (want == true && now - requestTs < settleWindowMs) {
                        showIntermediate(true)
                        return
                    }
                    showFinal(true)
                    // очищаем заявку только после выхода из окна стабилизации (или если заявка не про ON)
                    if (want == true) clearRequest() else requestedState = null
                }

                NfcAdapter.STATE_OFF -> {
                    // Если хотели OFF, то в «окно стабилизации» продолжаем держать UNAVAILABLE
                    if (want == false && now - requestTs < settleWindowMs) {
                        showIntermediate(false)
                        return
                    }
                    // Если только что запросили ON, игнорим мгновенный OFF из гонки
                    if (want == true && now - requestTs < settleWindowMs) return

                    showFinal(false)
                    // очищаем заявку только после выхода из окна стабилизации (или если заявка не про OFF)
                    if (want == false) clearRequest() else requestedState = null
                }
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        registerReceiver(nfcReceiver, IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED))

        val want = requestedState
        if (want != null) {
            // Пока есть активная «заявка» — ВСЕГДА показываем промежуточное (серый UNAVAILABLE)
            showIntermediate(want)
        } else {
            // Узнаём фактическое состояние и показываем его
            val adapter = NfcAdapter.getDefaultAdapter(this)
            showFinal(adapter?.isEnabled == true)
        }
    }

    override fun onStopListening() {
        super.onStopListening()
        try { unregisterReceiver(nfcReceiver) } catch (_: Exception) {}
    }

    override fun onClick() {
        // Антидребезг: пока идёт переключение — игнорируем повторный тап
        if (busy) return
        busy = true

        val adapter = NfcAdapter.getDefaultAdapter(this)
        val current = adapter?.isEnabled == true
        val target = !current

        // Запоминаем «заявку» и показываем UNAVAILABLE сразу
        requestedState = target
        requestTs = System.currentTimeMillis()
        showIntermediate(target)

        // Переключаем в фоне: последовательность попыток с ранним выходом + быстрый опрос состояния
        Thread {
            val ok = toggleNfcRobust(target)

            // Быстрый опрос состояния, чтобы не ждать broadcast
            waitForNfcState(target, timeoutMs = 1500L, stepMs = 100L)

            val isOnNow = NfcAdapter.getDefaultAdapter(this)?.isEnabled == true
            val age = System.currentTimeMillis() - requestTs

            runOnUi {
                // Если команда сработала и состояние уже верное — показываем финал сразу
                if (ok && isOnNow == target) {
                    showFinal(isOnNow)
                    clearRequest()
                } else if (requestedState != null && age < settleWindowMs) {
                    // Пока идёт «окно стабилизации» — НЕ рисуем финал, оставляем UNAVAILABLE
                    showIntermediate(target)
                } else {
                    showFinal(isOnNow)
                    if (requestedState != null && isOnNow == target) clearRequest()
                    if (!ok && requestedState != null && isOnNow != target) {
                        clearRequest()
                    }
                }
            }
        }.start()

        // Жёсткая страховка от «вечного busy» на случай, если не поймаем ни broadcast, ни опросом
        runOnUiDelayed(requestTimeoutMs + 200) {
            if (requestedState != null && System.currentTimeMillis() - requestTs >= requestTimeoutMs) {
                clearRequest()
                val real = NfcAdapter.getDefaultAdapter(this)?.isEnabled == true
                showFinal(real)
            }
        }
    }

    // ---- Надёжное переключение: пробуем разные механизмы до успеха ----
    private fun toggleNfcRobust(enable: Boolean): Boolean {
        val want = if (enable) "enable" else "disable"

        // 1) NfcAdapter.enable()/disable() через reflection — самый надёжный способ,
        //    работает через официальный NFC-сервис (требует WRITE_SECURE_SETTINGS)
        if (toggleViaAdapter(enable)) return true

        // 2) svc — на Xperia и ряде устройств это работает
        if (runAndCheckShell("svc nfc $want", enable)) return true

        // 3) /system/bin/cmd — часто нужен на части Sony/Pixel
        if (runAndCheck(arrayOf("/system/bin/cmd", "nfc", want), enable)) return true

        // 4) Обычный cmd — универсальный запасной вариант
        if (runAndCheck(arrayOf("cmd", "nfc", want), enable)) return true

        // 5) Последний шанс: подкрутить флаг и дать системе миг
        setNfcFlag(enable)
        try { Thread.sleep(120) } catch (_: InterruptedException) {}

        // После флага попробуем самые вероятные пути ещё раз
        if (runAndCheckShell("svc nfc $want", enable)) return true
        if (runAndCheck(arrayOf("/system/bin/cmd", "nfc", want), enable)) return true
        if (runAndCheck(arrayOf("cmd", "nfc", want), enable)) return true

        return false
    }

    /** Вызов NfcAdapter.enable()/disable() через reflection */
    private fun toggleViaAdapter(enable: Boolean): Boolean {
        return try {
            val adapter = NfcAdapter.getDefaultAdapter(this) ?: return false
            val method = adapter.javaClass.getMethod(if (enable) "enable" else "disable")
            method.invoke(adapter)
            // Даём NFC-сервису время на переключение
            Thread.sleep(300)
            val nowOn = NfcAdapter.getDefaultAdapter(this)?.isEnabled == true
            nowOn == enable
        } catch (_: Throwable) {
            false
        }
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

    /**
     * Промежуточное состояние — иконка тёмная (STATE_UNAVAILABLE),
     * текст под иконкой указывает процесс.
     */
    private fun showIntermediate(targetOn: Boolean) {
        setTileUi(
            label = "NFC",
            subtitle = if (targetOn) "Включение…" else "Выключение…",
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

    /** Единая точка обновления плитки: заголовок, подзаголовок и состояние (строго на UI) */
    private fun setTileUi(label: CharSequence, subtitle: CharSequence?, state: Int) {
        val tile = qsTile ?: return
        runOnUi {
            tile.state = state
            tile.label = label
            tile.subtitle = subtitle
            tile.updateTile()
        }
    }

    private fun clearRequest() {
        requestedState = null
        requestTs = 0L
        busy = false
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

    // --- утилиты для UI-потока ---
    private fun runOnUi(block: () -> Unit) {
        // mainExecutor доступен в TileService и безопасен из любого потока
        mainExecutor.execute(block)
    }
    private fun runOnUiDelayed(delayMs: Long, block: () -> Unit) {
        Thread {
            try { Thread.sleep(delayMs) } catch (_: InterruptedException) {}
            runOnUi(block)
        }.start()
    }
}
