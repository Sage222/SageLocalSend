package com.example

import android.app.Application
import com.example.data.TransferCoordinator
import com.example.service.SyncTransferService

class LocalSendApplication : Application() {
    lateinit var coordinator: TransferCoordinator
        private set

    override fun onCreate() {
        super.onCreate()
        SyncTransferService.ensureNotificationChannels(this)
        coordinator = TransferCoordinator(this)
    }
}
