/**************************************************************************
 * 음성우체부 (VoicePost) — Application entry point
 **************************************************************************/

package org.teslasoft.assistant.app

import android.app.Application

class MainApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        org.teslasoft.assistant.util.VoiceHubLink.install(this)
    }
}
