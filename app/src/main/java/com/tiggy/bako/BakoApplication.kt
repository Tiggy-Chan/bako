package com.tiggy.bako

import android.app.Application
import android.system.Os
import com.tiggy.bako.engine.HexagonSkelInstaller
import com.tiggy.bako.engine.NativeProcessEnv

class BakoApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        NativeProcessEnv.ensureWritableTempEnv(applicationContext)
        if (BuildConfig.ENABLE_HEXAGON_NPU) {
            val outDir = HexagonSkelInstaller.ensureInstalled(applicationContext)
            if (outDir != null) {
                runCatching {
                    val dspPath = "${outDir.absolutePath};/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/system/lib/rfsa/adsp"
                    Os.setenv("GGML_HEXAGON_LIBHTP_DIR", outDir.absolutePath, true)
                    Os.setenv("ADSP_LIBRARY_PATH", dspPath, true)
                    Os.setenv("CDSP_LIBRARY_PATH", dspPath, true)
                    Os.setenv("DSP_LIBRARY_PATH", dspPath, true)
                    Os.setenv("GGML_HEXAGON_DEVICES", "4", false)
                }
            }
        }
    }
}
