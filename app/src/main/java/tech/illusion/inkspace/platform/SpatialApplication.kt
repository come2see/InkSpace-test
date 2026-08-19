package tech.illusion.inkspace.platform

import android.app.Application
import com.pico.spatial.ui.foundation.dsl.launch
import tech.illusion.inkspace.mainApp

class SpatialApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        launch(::mainApp)
    }
}
