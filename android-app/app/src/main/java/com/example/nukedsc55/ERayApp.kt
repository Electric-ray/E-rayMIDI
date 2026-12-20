package com.example.nukedsc55

import android.app.Application

/** 앱 시작 시 Str 헬퍼를 초기화한다 (AndroidManifest 의 android:name=".ERayApp"). */
class ERayApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Str.init(this)
    }
}
