package com.sd.demo.downloader

import android.app.Application
import com.sd.lib.downloader.Downloader

class App : Application() {
  override fun onCreate() {
    super.onCreate()
    Downloader.init(this) {
      setDebug(true)
    }
  }
}
