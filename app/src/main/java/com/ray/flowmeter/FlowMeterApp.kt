package com.ray.flowmeter

import android.app.Application
import com.ray.flowmeter.worker.UsageSnapshotScheduler

class FlowMeterApp : Application() {
    override fun onCreate() {
        super.onCreate()
        UsageSnapshotScheduler.schedule(this)
    }
}
