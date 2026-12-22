package com.vectra.app.service

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.google.android.libraries.mapsplatform.turnbyturn.TurnByTurnManager
import com.vectra.app.ride.VectraNavigator

/** Por acá entrega el SDK de Google cada novedad de la ruta. */
class NavUpdatesService : Service() {
    private val turnByTurn = TurnByTurnManager.createInstance()

    private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (msg.what == TurnByTurnManager.MSG_NAV_INFO) {
                turnByTurn.readNavInfoFromBundle(msg.data)?.let { VectraNavigator.current?.onNavInfo(it) }
            }
        }
    })

    override fun onBind(intent: Intent?): IBinder = messenger.binder
}
