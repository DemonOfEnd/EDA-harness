package eh.execution

import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Report only model names or PCI IDs. Serial numbers and attached display records are never returned. */
internal object DisplayProbe {
    val result: Pair<List<String>,String> by lazy {
        when {
            System.getProperty("os.name").startsWith("Mac") -> mac()
            Files.isDirectory(Path.of("/sys/class/drm")) -> linux()
            else -> emptyList<String>() to "unavailable"
        }
    }

    private fun linux(): Pair<List<String>,String> {
        val models = mutableListOf<String>()
        val probe = runCatching {
            Files.newDirectoryStream(Path.of("/sys/class/drm")).use { files ->
                for (card in files.filter { it.fileName.toString().matches(Regex("card[0-9]+")) }) {
                    val pci = listOf("vendor","device").map { file ->
                        Files.readString(card.resolve("device/$file")).trim().also {
                            require(it.matches(Regex("0x[0-9a-fA-F]{4}")))
                        }
                    }
                    models += "PCI ${pci.joinToString(":")}"
                }
            }
        }
        return models.sorted() to if (probe.isSuccess) "linux-drm" else "partial"
    }

    private fun mac(): Pair<List<String>,String> = runCatching {
        val builder = ProcessBuilder("/usr/sbin/system_profiler","SPDisplaysDataType","-detailLevel","mini","-json","-timeout","4")
            .redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().apply {
            clear()
            put("LC_ALL","C")
            put("PATH","/usr/bin:/bin:/usr/sbin:/sbin")
            put("HOME",System.getProperty("user.home"))
            put("TMPDIR",System.getProperty("java.io.tmpdir"))
        }
        val p = builder.start()
        try {
            p.outputStream.close()
            var bytes = ByteArray(0)
            val read = thread(isDaemon=true,name="eh-gpu-discovery") {
                runCatching { bytes = p.inputStream.use { it.readNBytes(1048577) } }
            }
            check(p.waitFor(6,TimeUnit.SECONDS) && p.exitValue()==0)
            read.join(1000)
            check(!read.isAlive && bytes.size in 1..1048576)
            val models = Json.parseToJsonElement(bytes.decodeToString()).jsonObject.getValue("SPDisplaysDataType").jsonArray
                .mapNotNull { it.jsonObject["sppci_model"]?.jsonPrimitive?.contentOrNull?.take(128) }
                .filter { it.isNotBlank() && it.none(Char::isISOControl) }.distinct().sorted()
            models to "macos-displays"
        } finally {
            if (p.isAlive) {
                p.descendants().use { handles -> handles.forEach { it.destroyForcibly() } }
                p.destroyForcibly()
            }
            p.inputStream.close()
        }
    }.getOrElse { emptyList<String>() to "unavailable" }
}
