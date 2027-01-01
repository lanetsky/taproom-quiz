package ru.quiztv.app

import android.content.res.AssetManager
import ru.quiztv.core.AssetProvider
import java.io.IOException

class AndroidAssetProvider(private val assets: AssetManager) : AssetProvider {
    override fun read(path: String): ByteArray? {
        return try {
            assets.open(path).use { it.readBytes() }
        } catch (_: IOException) {
            null
        }
    }
}
