package gg.neighbor.musedive

import android.app.Application
import gg.neighbor.musedive.session.PilotSession

class MuseDiveApp : Application() {
    lateinit var session: PilotSession
        private set

    override fun onCreate() {
        super.onCreate()
        session = PilotSession(applicationContext)
    }
}
