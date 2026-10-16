package com.amanoteam.kad

import android.content.Context
import java.io.File

object Kad {
    init {
        System.loadLibrary("kad")
    }

    @JvmStatic
    external fun kadMain(arguments: Array<String>): Int

    fun caBundle(context: Context): File {
        val file = File(context.filesDir, "cert.pem")
        if (!file.exists()) {
            file.writeBytes(context.assets.open("cert.pem").use { it.readBytes() })
        }
        return file
    }
}
