package eh.harness

import eh.kernel.Code
import kotlinx.serialization.json.*

/** Required result members are stable. Domain-specific result objects may add fields. */
internal fun outputSchema(name: String): JsonObject {
    fun obj(vararg keys: String) = buildJsonObject {
        put("type","object")
        if (keys.isNotEmpty()) put("required",json(keys.toList()))
    }
    fun array(item: JsonObject) = buildJsonObject { put("type","array"); put("items",item) }
    fun either(one: JsonObject, two: JsonObject) = buildJsonObject { putJsonArray("oneOf") { add(one); add(two) } }
    val task = obj("id","project","operation","state","progress","attempt","dependencies")
    val proof = obj("proof","revision","policy","accepted","mode","required","technology","checks")
    val data = when (name) {
        "engine_capabilities" -> obj("schema","hardware","limits","executables","backends","minimumPublishMode")
        "project_open" -> obj("project","sequence")
        "project_state" -> obj("head")
        "project_query" -> either(obj(),array(obj()))
        "project_context" -> obj("project","domain","revision","proof","accepted","statuses","findings",
            "required","requirements","otherRejectedProofs","contextBytes","omitted")
        "design_compare" -> obj()
        "design_inspect" -> obj("domain","revision","artifacts")
        "design_create","design_import","design_patch","thermal_create","thermal_patch","revision_restore" ->
            obj("publication","verification")
        "design_export" -> obj("file","artifact")
        "task_submit","task_resume","task_cancel","optimize","experiment_run","benchmark_run" -> task
        "task_status" -> either(task,array(task))
        "simulate","verify" -> proof
        "evidence_read" -> either(proof,obj("hash","bytes","offset","nextOffset","eof","untrusted","encoding","content"))
        "memory_query" -> array(obj("kind","provenance","trust","scope"))
        "revision_checkpoint" -> obj("project","name","revision")
        "electric_read" -> obj("version","input","artifact","hash","content","nextOffset","eof","untrusted")
        else -> error("Tool lacks a result contract")
    }
    fun branch(ok: Boolean, member: String) = buildJsonObject {
        putJsonObject("properties") { putJsonObject("ok") { put("const",ok) } }
        put("required",json(listOf(member)))
    }
    return buildJsonObject {
        put("type","object")
        put("additionalProperties",false)
        put("required",json(listOf("ok")))
        put("maxProperties",2)
        putJsonObject("properties") {
            putJsonObject("ok") { put("type","boolean") }
            put("data",data)
            putJsonObject("error") {
                put("type","object")
                put("additionalProperties",false)
                put("required",json(listOf("code","message")))
                putJsonObject("properties") {
                    put("code",enumField<Code>().schema)
                    put("message",textField(1024).schema)
                    put("details",obj())
                }
            }
        }
        putJsonArray("oneOf") { add(branch(true,"data")); add(branch(false,"error")) }
    }
}
