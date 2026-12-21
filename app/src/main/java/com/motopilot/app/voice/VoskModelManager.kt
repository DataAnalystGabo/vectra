package com.motopilot.app.voice

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

sealed interface VoskModelState {
    data object NotDownloaded : VoskModelState
    data class Downloading(val progressPercent: Int) : VoskModelState
    data object Extracting : VoskModelState
    data class Ready(val modelPath: String) : VoskModelState
    data class Error(val message: String) : VoskModelState
}

/**
 * Gestiona la descarga única y almacenamiento persistente offline del modelo liviano
 * de español de Vosk (vosk-model-small-es-0.42, ~39 MB) en el almacenamiento interno de la app.
 */
class VoskModelManager(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadInProgress = AtomicBoolean(false)

    private val modelsRootDir = File(appContext.filesDir, "vosk-models")
    private val finalModelDir = File(modelsRootDir, MODEL_DIR_NAME)

    private val _state = MutableStateFlow<VoskModelState>(initialState())
    val state: StateFlow<VoskModelState> = _state.asStateFlow()

    private fun initialState(): VoskModelState {
        return if (isValidModelDir(finalModelDir)) {
            Log.i(TAG, "Modelo Vosk offline ya disponible en ${finalModelDir.absolutePath}")
            VoskModelState.Ready(finalModelDir.absolutePath)
        } else {
            VoskModelState.NotDownloaded
        }
    }

    fun ensureModelReady() {
        if (isValidModelDir(finalModelDir)) {
            _state.value = VoskModelState.Ready(finalModelDir.absolutePath)
            return
        }
        downloadModel()
    }

    fun downloadModel() {
        if (!downloadInProgress.compareAndSet(false, true)) return

        scope.launch {
            val tempZip = File(modelsRootDir, "$MODEL_DIR_NAME.zip.tmp")
            val tempExtractDir = File(modelsRootDir, "$MODEL_DIR_NAME.extract.tmp")
            try {
                if (!modelsRootDir.exists()) {
                    modelsRootDir.mkdirs()
                }
                if (tempZip.exists()) tempZip.delete()
                if (tempExtractDir.exists()) tempExtractDir.deleteRecursively()

                _state.value = VoskModelState.Downloading(0)
                Log.i(TAG, "Descargando modelo Vosk desde $MODEL_URL ...")
                downloadFileWithProgress(MODEL_URL, tempZip)

                _state.value = VoskModelState.Extracting
                Log.i(TAG, "Descomprimiendo modelo Vosk...")
                unzipSafely(tempZip, tempExtractDir)

                val extractedModelRoot = findModelRootDir(tempExtractDir)
                    ?: throw IOException("El archivo descargado no contiene un modelo Vosk válido.")

                if (finalModelDir.exists()) {
                    finalModelDir.deleteRecursively()
                }
                if (!extractedModelRoot.renameTo(finalModelDir)) {
                    extractedModelRoot.copyRecursively(finalModelDir, overwrite = true)
                }

                if (!isValidModelDir(finalModelDir)) {
                    throw IOException("Falló la verificación del modelo Vosk extraído.")
                }

                Log.i(TAG, "Modelo Vosk listo offline en ${finalModelDir.absolutePath}")
                _state.value = VoskModelState.Ready(finalModelDir.absolutePath)
            } catch (e: Exception) {
                Log.e(TAG, "Error descargando/preparando modelo Vosk.", e)
                _state.value = VoskModelState.Error(
                    "No se pudo descargar el modelo offline: ${e.localizedMessage ?: "revisá tu conexión"}"
                )
            } finally {
                if (tempZip.exists()) tempZip.delete()
                if (tempExtractDir.exists()) tempExtractDir.deleteRecursively()
                downloadInProgress.set(false)
            }
        }
    }

    fun release() {
        scope.cancel()
    }

    private fun downloadFileWithProgress(startUrl: String, destination: File) {
        var currentUrl = startUrl
        var redirects = 0
        var connection: HttpURLConnection

        while (true) {
            connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                requestMethod = "GET"
            }
            val code = connection.responseCode
            if (code in listOf(
                    HttpURLConnection.HTTP_MOVED_PERM,
                    HttpURLConnection.HTTP_MOVED_TEMP,
                    HttpURLConnection.HTTP_SEE_OTHER,
                    307,
                    308
                )
            ) {
                val location = connection.getHeaderField("Location")
                    ?: throw IOException("Redirección HTTP sin destino (código $code).")
                connection.disconnect()
                if (++redirects > 5) throw IOException("Demasiadas redirecciones descargando modelo.")
                currentUrl = URL(URL(currentUrl), location).toString()
                continue
            }
            if (code !in 200..299) {
                connection.disconnect()
                throw IOException("Error HTTP $code al descargar el modelo Vosk.")
            }
            break
        }

        try {
            val totalBytes = connection.contentLengthLong.takeIf { it > 0L } ?: ESTIMATED_ZIP_BYTES
            var downloadedBytes = 0L
            var lastReportedPercent = -1

            BufferedInputStream(connection.inputStream).use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read
                        val percent = ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
                        if (percent != lastReportedPercent) {
                            lastReportedPercent = percent
                            _state.value = VoskModelState.Downloading(percent)
                        }
                    }
                    output.flush()
                }
            }
            _state.value = VoskModelState.Downloading(100)
        } finally {
            connection.disconnect()
        }
    }

    private fun unzipSafely(zipFile: File, targetDir: File) {
        targetDir.mkdirs()
        val canonicalTargetPath = targetDir.canonicalPath + File.separator

        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            val buffer = ByteArray(16 * 1024)
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(targetDir, entry.name)
                val canonicalOutPath = outFile.canonicalPath
                if (!canonicalOutPath.startsWith(canonicalTargetPath)) {
                    throw SecurityException("Entrada ZIP inválida detectada: ${entry.name}")
                }

                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        while (true) {
                            val len = zis.read(buffer)
                            if (len <= 0) break
                            fos.write(buffer, 0, len)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun findModelRootDir(extractRoot: File): File? {
        if (isValidModelDir(extractRoot)) return extractRoot
        return extractRoot.listFiles()
            ?.firstOrNull { child -> child.isDirectory && isValidModelDir(child) }
    }

    private fun isValidModelDir(dir: File): Boolean {
        return dir.isDirectory &&
            File(dir, "conf/model.conf").isFile &&
            File(dir, "am/final.mdl").isFile
    }

    companion object {
        private const val TAG = "MotoPilot.VoskModel"
        private const val MODEL_DIR_NAME = "vosk-model-small-es-0.42"
        private const val MODEL_URL =
            "https://alphacephei.com/vosk/models/vosk-model-small-es-0.42.zip"
        private const val ESTIMATED_ZIP_BYTES = 39_500_000L
    }
}
