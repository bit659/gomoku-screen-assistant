package com.gomoku.assist

import org.opencv.android.OpenCVLoader

/** OpenCV 初始化。AAR 里带了 jniLibs，直接 loadLibrary 最稳。 */
object Cv {

    @Volatile
    var ok = false
        private set

    @Volatile
    var message = "未初始化"
        private set

    fun init(): Boolean {
        if (ok) return true
        try {
            System.loadLibrary("opencv_java4")
            ok = true
            message = "OpenCV ${org.opencv.core.Core.VERSION} 已加载"
            return true
        } catch (t: Throwable) {
            message = "loadLibrary 失败：${t.message}"
        }
        try {
            ok = OpenCVLoader.initLocal()
            if (ok) message = "OpenCV ${org.opencv.core.Core.VERSION} 已加载（initLocal）"
        } catch (t: Throwable) {
            message = "OpenCV 初始化失败：${t.message}"
        }
        return ok
    }
}