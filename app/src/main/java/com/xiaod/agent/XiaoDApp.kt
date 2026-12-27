package com.xiaod.agent

import android.app.Application
import com.xiaod.agent.core.AppGraph

class XiaoDApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppGraph.init(this)
    }
}
