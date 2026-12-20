package com.wscanplus.android

import android.app.Application
import com.wscanplus.android.core.AgentMcpServer
import com.wscanplus.android.core.UpdateChecker
import com.wscanplus.android.data.db.AppDatabase
import com.wscanplus.android.service.UpdateCheckScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class WscanPlusApplication : Application() {
    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }
    val mcpServer: AgentMcpServer by lazy { AgentMcpServer(this) }

    private val appScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onCreate() {
        super.onCreate()
        try {
            UpdateCheckScheduler.syncSchedule(this)
        } catch (_: Exception) {}

        appScope.launch {
            try {
                UpdateChecker.checkIfDue(applicationContext)
            } catch (_: Exception) {}
        }
    }
}
