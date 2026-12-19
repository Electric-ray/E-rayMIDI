package com.example.nukedsc55

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * PlaybackService — 연결(재생) 중에 앱 프로세스를 "포그라운드 서비스"(미디어 재생)로 올려 두는 서비스.
 *
 * 왜 필요한가
 *  PARTIAL_WAKE_LOCK은 CPU가 잠들지 않게 할 뿐이다. 앱이 백그라운드로 가면(화면 끔, 다른 앱 사용)
 *  Android는 프로세스를 낮은 스케줄링 등급으로 내리고, 많은 기기에서 작은 코어 위주로만 돌게 만든다.
 *  에뮬레이션 렌더 스레드(S-MU2000 약 50%대, 88emu SC-88 계열 등)는 그 상태에서 용량이 모자라 재생이 끊긴다.
 *  포그라운드 서비스로 올라가 있으면 프로세스가 "사용자가 인지하는 작업 중"으로 분류되어 이 강등이 없다.
 *
 * 하는 일의 전부
 *  알림 1개를 띄우고 startForeground()를 호출해 프로세스 등급을 유지하는 것뿐이다. 엔진/오디오/MIDI는
 *  여전히 MainActivity가 소유하고 관리한다(엔진 소유권 이전 없음 → 기존 동작을 바꾸지 않는다).
 *  MainActivity가 연결을 시작할 때 start(), 정지/종료할 때 stop()을 부른다.
 *
 * 주의
 *  - start()는 화면에 보이는 Activity에서 불러야 한다(Android 12+는 백그라운드에서의 포그라운드 서비스 시작을 제한).
 *  - Android 13+에서 알림 권한(POST_NOTIFICATIONS)을 거부해도 서비스는 동작한다. 알림만 안 보인다.
 *  - 이 서비스가 시작 실패해도 앱은 예전처럼(웨이크락 + 화면 켜둠) 동작해야 하므로 예외를 밖으로 던지지 않는다.
 */
class PlaybackService : Service() {

    companion object {
        private const val TAG = "PlaybackService"
        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 1
        private const val EXTRA_LABEL = "label"

        /** 연결 시작 시 호출. 성공 여부를 반환한다(실패해도 예외 없음). 이미 실행 중이면 알림 문구만 갱신된다. */
        fun start(context: Context, label: String): Boolean = try {
            context.startForegroundService(
                Intent(context, PlaybackService::class.java).putExtra(EXTRA_LABEL, label)
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "포그라운드 서비스 시작 실패 — 백그라운드에서 재생이 끊길 수 있음", e)
            false
        }

        /** 정지/종료 시 호출. 실행 중이 아니어도 안전하다. */
        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, PlaybackService::class.java)) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val label = intent?.getStringExtra(EXTRA_LABEL).orEmpty()
        createChannel()
        try {
            startForeground(
                NOTIFICATION_ID, buildNotification(label),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } catch (e: Exception) {
            // startForegroundService()로 시작했으면 startForeground()를 못 부른 채 두면 시스템이 앱을 죽일 수 있어서,
            // 실패하면 서비스를 바로 내린다(앱 기능은 그대로 유지).
            Log.w(TAG, "startForeground 실패 — 서비스 종료", e)
            stopSelf()
        }
        // 프로세스가 죽으면 엔진도 같이 죽으므로, 시스템이 서비스만 되살려 봐야 의미가 없다.
        return START_NOT_STICKY
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.svc_channel_name), NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.svc_channel_desc)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(label: String): Notification {
        val text = if (label.isEmpty()) getString(R.string.svc_text_connected) else getString(R.string.svc_text_label, label)
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_midi)
            .setContentTitle("E-ray MIDI")
            .setContentText(text)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)

        // 알림을 누르면 이미 떠 있는 앱 화면으로 돌아간다(새로 만들지 않고 기존 작업을 앞으로).
        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            builder.setContentIntent(
                PendingIntent.getActivity(
                    this, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        }
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }
}
