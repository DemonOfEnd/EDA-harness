package eh.harness

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import eh.vlsi.Electric
import kotlinx.serialization.json.*

/** Control group B exposes only a byte-pinned native read and no design verdict. */
internal fun minimalAdapter(repo: Repository, runner: ProcessRunner, options: Options): Tool {
    val artifacts = setOf("extracted.tsv","stats.tsv","drc.tsv","hierarchy.tsv","design.spi")
    return Tool("electric_read","Read one local JELIB through Electric. Return raw text from a selected artifact. No verification verdict.",
        listOf("file","sha256"),mapOf("file" to identifier,"sha256" to digest,
            "artifact" to textField(options=artifacts.sorted()), "offset" to numberField(0,8*1024*1024),
            "length" to numberField(1,16384)),projectScoped=false) { a ->
        val input = repo.workspace.importBytes(a.string("file"),4*1024*1024)
        val hash = sha256(input)
        ensure(hash == a.string("sha256"),Code.INTEGRITY) { "Imported JELIB hash changed" }
        val token = Cancellation(runner.governor.limits.taskSeconds)
        repo.workspace.transient { dir ->
            Workspace(dir).use { local ->
                val cas = Cas(local,minOf(runner.governor.limits.diskMiB*MIB,64*MIB))
                val file = Artifact("design.jelib",cas.put(input),"application/vnd.electric.jelib","schematic",true)
                val port = FilesPort(cas,token,listOf(file))
                val info = Electric(options.electric,local,runner,token).execute("read",buildJsonObject {},port)
                val name = a.opt("artifact") ?: "extracted.tsv"
                val blob = port.file(name).blob
                val contents = port.text(name)
                val start = a.int("offset",0)
                ensure(start <= contents.length) { "Offset beyond artifact" }
                val end = minOf(start+a.int("length",4096),contents.length)
                repo.db.write { it.audit("system","baseline-read",hash) }
                buildJsonObject {
                    put("untrusted",true)
                    put("version",info.getValue("version"))
                    put("input",hash)
                    put("artifact",name)
                    put("hash",blob.hash)
                    put("content",contents.substring(start,end))
                    put("nextOffset",end)
                    put("eof",end == contents.length)
                }
            }
        }
    }
}
