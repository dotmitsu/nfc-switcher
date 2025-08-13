package ru.azbuka_it.nfcswitcher

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings

class NfcTilePreferencesActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // На Android 14+ просто отправляем пользователя в системные настройки NFC
        try {
            val intent = Intent(Settings.ACTION_NFC_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            startActivity(intent)
        } catch (_: Throwable) {
            // как fallback можно открыть общие настройки
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Throwable) { /* ignore */ }
        }

        finish() // сразу закрываем нашу прокладку
    }
}
