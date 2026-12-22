package android.content

import java.io.InputStream

// Desktop stand-ins so PredictionEngine.loadFromAssets compiles off-device. Never called here.
abstract class AssetManager {
    abstract fun open(name: String): InputStream
}

abstract class Context {
    abstract val assets: AssetManager
}
