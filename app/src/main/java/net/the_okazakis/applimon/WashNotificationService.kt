package net.the_okazakis.applimon

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class WashNotificationService : Service(), TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    @Volatile
    private var isTtsReady = false
    private var pendingTextToSpeak: String? = null
    private var serviceJob: Job? = null
    private var originalVolume = -1
    private val client = OkHttpClient()

    private val channelId = "WashNotifServiceChannel"
    private val notificationId = 101

    companion object {
        const val ACTION_TEST_SPEAK = "net.the_okazakis.applimon.ACTION_TEST_SPEAK"
        const val EXTRA_TEST_TEXT = "extra_test_text"
        const val EXTRA_TEST_VOLUME = "extra_test_volume"
    }

    override fun onCreate() {
        super.onCreate()
        tts = TextToSpeech(this, this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        updateNotification("バックグラウンドで監視中...")

        if (intent?.action == ACTION_TEST_SPEAK) {
            val testText = intent.getStringExtra(EXTRA_TEST_TEXT) ?: "テスト発声です。音声の設定は正常です。"
            val testVolume = intent.getIntExtra(EXTRA_TEST_VOLUME, WashingManager.targetVolumePercent)
            WashingManager.targetVolumePercent = testVolume
            speak(testText)
            return START_STICKY
        }

        val sharedPref = getSharedPreferences("WashNotifPrefs", MODE_PRIVATE)
        WashingManager.targetVolumePercent = sharedPref.getInt("volumePercent", WashingManager.targetVolumePercent)

        serviceJob?.cancel()
        serviceJob = CoroutineScope(Dispatchers.IO).launch {
            while (true) {
                try {
                    val prefs = PreferenceUtils.getEncryptedPrefs(this@WashNotificationService)
                    val currentToken = prefs.getString("token", "") ?: ""
                    val currentSecret = prefs.getString("secret", "") ?: ""
                    
                    if (currentToken.isNotEmpty() && currentSecret.isNotEmpty()) {
                        // 機器1の監視
                        val id1 = prefs.getString("deviceId1", prefs.getString("deviceId", "")) ?: ""
                        val name1 = prefs.getString("deviceName1", prefs.getString("deviceName", "洗濯機")) ?: "洗濯機"
                        val start1 = prefs.getString("startSpokenPhrase1", prefs.getString("startSpokenPhrase", "動作を開始しました。")) ?: ""
                        val end1 = prefs.getString("spokenPhrase1", prefs.getString("spokenPhrase", "動作が終わりました。")) ?: ""
                        
                        if (id1.isNotEmpty()) {
                            fetchPowerStatus(currentToken, currentSecret, id1, name1, start1, end1, WashingManager.device1)
                        }

                        // 機器2の監視
                        val id2 = prefs.getString("deviceId2", "") ?: ""
                        val name2 = prefs.getString("deviceName2", "乾燥機") ?: "乾燥機"
                        val start2 = prefs.getString("startSpokenPhrase2", "乾燥を開始しました。") ?: ""
                        val end2 = prefs.getString("spokenPhrase2", "乾燥が終わりました。") ?: ""

                        if (id2.isNotEmpty()) {
                            fetchPowerStatus(currentToken, currentSecret, id2, name2, start2, end2, WashingManager.device2)
                        }
                    } else {
                        Log.e("SwitchBotService", "トークンまたはシークレットが設定されていません")
                    }
                } catch (e: Exception) {
                    Log.e("SwitchBotService", "設定読み込みエラー: ${e.message}")
                }
                delay(WashingManager.checkIntervalMs)
            }
        }

        return START_STICKY
    }

    private fun updateNotification(contentText: String) {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("AppliMon10")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentIntent(pendingIntent)
            .setOnlyAlertOnce(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(notificationId, notification)
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val result = tts?.setLanguage(Locale.JAPANESE)
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                Log.w("SwitchBotService", "日本語TTSデータが不完全なためデフォルト言語を設定します")
                tts?.setLanguage(Locale.getDefault())
            }

            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            tts?.setAudioAttributes(audioAttributes)

            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { restoreOriginalVolume() }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { restoreOriginalVolume() }
            })
            isTtsReady = true
            Log.d("SwitchBotService", "TTS初期化完了")

            pendingTextToSpeak?.let { text ->
                pendingTextToSpeak = null
                speak(text)
            }
        } else {
            Log.e("SwitchBotService", "TTS初期化失敗: $status")
        }
    }

    private fun fetchPowerStatus(token: String, secret: String, deviceId: String, deviceName: String, startPhrase: String, endPhrase: String, state: DeviceState) {
        try {
            val t = System.currentTimeMillis().toString()
            val nonce = UUID.randomUUID().toString()
            val stringToSign = "$token$t$nonce"

            val mac = Mac.getInstance("HmacSHA256")
            val secretKeySpec = SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256")
            mac.init(secretKeySpec)
            val hmacBytes = mac.doFinal(stringToSign.toByteArray(Charsets.UTF_8))
            val sign = Base64.encodeToString(hmacBytes, Base64.NO_WRAP)

            val cleanDeviceId = deviceId.replace(":", "").replace("-", "").replace(" ", "").trim().uppercase()
            val request = Request.Builder()
                .url("https://api.switch-bot.com/v1.1/devices/$cleanDeviceId/status")
                .addHeader("Authorization", token)
                .addHeader("sign", sign)
                .addHeader("nonce", nonce)
                .addHeader("t", t)
                .addHeader("Content-Type", "application/json; charset=utf8")
                .build()

            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val responseBody = response.body?.string() ?: return
                    Log.d("SwitchBotService", "レスポンス全文($deviceName): $responseBody")
                    val jsonObject = JSONObject(responseBody)
                    val statusCode = jsonObject.optInt("statusCode", -1)
                    val message = jsonObject.optString("message", "")

                    if (statusCode != 100) {
                        Log.e("SwitchBotService", "SwitchBot APIエラー ($deviceName): statusCode=$statusCode, msg=$message")
                        val errDetail = when (statusCode) {
                            190 -> {
                                val availableDevices = fetchDeviceList(token, secret)
                                if (availableDevices.isNotEmpty()) {
                                    "デバイスID「$deviceId」が無効です(wrong deviceId)。\n\n【アカウントの登録機器一覧】\n$availableDevices\n\n「プラグの入力」画面で上記のIDを設定してください。"
                                } else {
                                    "デバイスID「$deviceId」が無効です(wrong deviceId)。\nSwitchBotアプリの機器情報でBLE MAC (12桁) を確認してください。"
                                }
                            }
                            160 -> "トークンまたはシークレットが無効です(unauthorized)。"
                            else -> "APIエラー (code $statusCode: $message)"
                        }
                        state.statusText.value = "【 $deviceName: 設定エラー 】\n\n$errDetail"
                        state.statusColor.value = Color.RED
                        return
                    }

                    val body = jsonObject.optJSONObject("body") ?: return
                    
                    val powerWatts = parsePowerWatts(body)

                    Log.e("SwitchBotService", "現在の消費電力($deviceName): $powerWatts W")

                    val currentTimeMillis = System.currentTimeMillis()
                    val currentTimeStr = SimpleDateFormat("HH時mm分", Locale.JAPAN).format(Date())

                    if (powerWatts > 5.0) {
                        if (!state.isWashing) {
                            if (currentTimeMillis - state.lastCompletionTime > WashingManager.cooldownDurationMs) {
                                state.isWashing = true
                                state.startTimeStr = currentTimeStr
                                state.startTimeMillis = currentTimeMillis

                                speak(startPhrase)
                                state.statusText.value = "【 $deviceName: 動作中 】\n\n開始時刻: ${state.startTimeStr}\n経過時間: 0分0秒\n(現在: $powerWatts W)"
                                state.statusColor.value = Color.BLACK
                            } else {
                                val remainingMin = ((WashingManager.cooldownDurationMs - (currentTimeMillis - state.lastCompletionTime)) / 60000) + 1
                                state.statusText.value = "【 $deviceName: 誤検知防止ロック中 】\n\n(現在: ${powerWatts}W 検知中)\nロック残り: 約$remainingMin 分\n※「ロックを強制解除」で開始"
                                Log.e("SwitchBotService", "電力(${powerWatts}W)を検知しましたが、ガード期間中のため開始しません。残り約${remainingMin}分")
                            }
                        } else {
                            val elapsedMs = currentTimeMillis - state.startTimeMillis
                            val elapsedMinutes = elapsedMs / 60000
                            val elapsedSeconds = (elapsedMs % 60000) / 1000
                            
                            state.statusText.value = "【 $deviceName: 動作中 】\n\n開始時刻: ${state.startTimeStr}\n経過時間: ${elapsedMinutes}分${elapsedSeconds}秒\n(現在: $powerWatts W)"
                        }
                    } else if (powerWatts < 1.0 && state.isWashing) {
                        state.isWashing = false
                        state.lastCompletionTime = currentTimeMillis
                        speak(endPhrase)

                        val totalElapsedMs = currentTimeMillis - state.startTimeMillis
                        val totalElapsedMinutes = totalElapsedMs / 60000
                        val totalElapsedSeconds = (totalElapsedMs % 60000) / 1000

                        state.statusText.value = "【 $deviceName: 完了 】\n\n開始時刻: ${state.startTimeStr}\n終了時刻: $currentTimeStr\n(所要時間: ${totalElapsedMinutes}分${totalElapsedSeconds}秒)"
                        state.statusColor.value = Color.BLUE

                    } else if (!state.isWashing) {
                        val passedTime = currentTimeMillis - state.lastCompletionTime
                        if (passedTime < WashingManager.cooldownDurationMs) {
                            val remainingMin = ((WashingManager.cooldownDurationMs - passedTime) / 60000) + 1
                            state.statusText.value = "【 $deviceName: 完了・ガード中 】\n\n誤検知防止ロック残り: 約$remainingMin 分\n(現在: $powerWatts W)"
                        } else {
                            state.statusText.value = "【 $deviceName: 待機中 】\n\n(現在: $powerWatts W)"
                            state.statusColor.value = Color.BLACK
                            // updateNotification("$deviceName 待機中...") // 2台あると通知が頻繁に書き換わるので待機中は抑制してもいいかも
                        }
                    }
                } else {
                    Log.e("SwitchBotService", "HTTPエラー: ${response.code}")
                }
            }
        } catch (e: Exception) {
            Log.e("SwitchBotService", "例外エラー: ${e.message}")
        }
    }

    private fun fetchDeviceList(token: String, secret: String): String {
        try {
            val t = System.currentTimeMillis().toString()
            val nonce = UUID.randomUUID().toString()
            val stringToSign = "$token$t$nonce"

            val mac = Mac.getInstance("HmacSHA256")
            val secretKeySpec = SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256")
            mac.init(secretKeySpec)
            val hmacBytes = mac.doFinal(stringToSign.toByteArray(Charsets.UTF_8))
            val sign = Base64.encodeToString(hmacBytes, Base64.NO_WRAP)

            val request = Request.Builder()
                .url("https://api.switch-bot.com/v1.1/devices")
                .addHeader("Authorization", token)
                .addHeader("sign", sign)
                .addHeader("nonce", nonce)
                .addHeader("t", t)
                .addHeader("Content-Type", "application/json; charset=utf8")
                .build()

            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val responseBody = response.body?.string() ?: return ""
                    Log.e("SwitchBotService", "アカウント登録デバイス一覧: $responseBody")
                    val jsonObject = JSONObject(responseBody)
                    if (jsonObject.optInt("statusCode") == 100) {
                        val body = jsonObject.optJSONObject("body")
                        val deviceList = body?.optJSONArray("deviceList")
                        if (deviceList != null) {
                            val namesAndIds = mutableListOf<String>()
                            for (i in 0 until deviceList.length()) {
                                val dev = deviceList.getJSONObject(i)
                                val dName = dev.optString("deviceName")
                                val dId = dev.optString("deviceId")
                                val dType = dev.optString("deviceType")
                                namesAndIds.add("・$dName ($dType): $dId")
                            }
                            return namesAndIds.joinToString("\n")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("SwitchBotService", "デバイス一覧取得エラー: ${e.message}")
        }
        return ""
    }

    private fun parsePowerWatts(body: JSONObject): Double {
        val keys = listOf("watt", "watts", "weight", "power", "powerWatts")
        for (key in keys) {
            if (body.has(key)) {
                val strVal = body.optString(key)
                val dblVal = strVal.toDoubleOrNull() ?: body.optDouble(key, 0.0)
                if (dblVal > 0.0) return dblVal
            }
        }
        if (body.has("electricCurrent") && body.has("voltage")) {
            val current = body.optString("electricCurrent").toDoubleOrNull() ?: body.optDouble("electricCurrent", 0.0)
            val voltage = body.optString("voltage").toDoubleOrNull() ?: body.optDouble("voltage", 0.0)
            val currentAmp = if (current > 100) current / 1000.0 else current
            return currentAmp * voltage
        }
        return 0.0
    }

    private fun speak(text: String) {
        if (text.isEmpty()) return
        if (WashingManager.targetVolumePercent <= 0) {
            Log.d("SwitchBotService", "音量が0%のため発声をスキップします")
            return
        }
        if (!isTtsReady) {
            Log.d("SwitchBotService", "TTS初期化中のため発声要求を保存します: $text")
            pendingTextToSpeak = text
            return
        }

        try {
            val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
            if (originalVolume == -1) {
                originalVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            }
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val targetVolume = (maxVolume * (WashingManager.targetVolumePercent / 100.0)).toInt().coerceIn(1, maxVolume)

            try {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVolume, 0)
                audioManager.setStreamVolume(AudioManager.STREAM_ALARM, targetVolume, 0)
            } catch (e: Exception) {
                Log.w("SwitchBotService", "音量設定失敗（マナーモード制限等の可能性）: ${e.message}")
            }

            val utteranceId = "WashUtterance_${System.currentTimeMillis()}"
            val params = Bundle()
            params.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        } catch (e: Exception) {
            Log.e("SwitchBotService", "speak例外エラー: ${e.message}")
        }
    }

    private fun restoreOriginalVolume() {
        if (originalVolume != -1) {
            try {
                val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, originalVolume, 0)
            } catch (e: Exception) {
                Log.w("SwitchBotService", "音量復元失敗: ${e.message}")
            } finally {
                originalVolume = -1
            }
        }
    }

    private fun createNotificationChannel() {
        val serviceChannel = NotificationChannel(
            channelId, "AppliMon10 監視サービス",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(serviceChannel)
    }

    override fun onDestroy() {
        serviceJob?.cancel()
        tts?.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? { return null }
}
