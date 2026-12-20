package com.example.nukedsc55

import android.content.Context

/**
 * Str.kt — Context 가 없는 클래스(엔진, RTP 세션, USB 매니저 등)가 화면에 보일 문구를
 * strings.xml(다국어)에서 가져오기 위한 작은 헬퍼.
 *
 * ERayApp(Application)이 시작할 때 init() 으로 applicationContext 를 넣어 둔다.
 * Activity/Service/Dialog 처럼 Context 가 있는 곳은 getString() 을 그냥 쓰면 된다.
 * 개발용 로그(Log.*)는 번역하지 않고 한글 그대로 둔다.
 */
object Str {
    @Volatile private var app: Context? = null

    fun init(c: Context) { app = c.applicationContext ?: c }

    /** 문구를 가져온다. args 가 있으면 %1$s 형식으로 채운다. 초기화 전이면 빈 문자열. */
    fun get(id: Int, vararg args: Any?): String {
        val c = app ?: return ""
        return if (args.isEmpty()) c.getString(id) else c.getString(id, *args)
    }
}
