package eh.vlsi

import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.*

/** Validate the full historical selection without installing a candidate or rerunning a solver. */
object ExperimentReview {
    fun read(repo: Repository, project: String, id: String): SearchReport {
        val blob = repo.reference(project,id)
        ensure(repo.db.read { it.value("SELECT 1 FROM refs WHERE project=? AND owner=? AND name='experiment' AND hash=?",
            project,id,id) } != null,Code.NOT_FOUND) { "No experiment report in this project" }
        val encoded = repo.cas.decode<JsonObject>(blob)
        val report = Canonical.parse<SearchReport>(Canonical.render(encoded))
        ensure(report.trials.size in 1..report.plan.budget && Canonical.hash(encoded) == id,Code.INTEGRITY) {
            "Invalid experiment report"
        }
        val baseline = report.plan.baseline
        val base = repo.revision(project,baseline)
        val intent = repo.cas.decode<Intent>(base.artifact("intent.json").blob)
        // Early schema-1 intents predate hierarchy. Reproduce the original seed ordering and bytes.
        val legacy = "hierarchical" !in encoded.getValue("trials").jsonArray.first().jsonObject
            .getValue("measurement").jsonObject.getValue("intent").jsonObject
        val replay = Search(intent,report.plan,legacy)
        for ((i,trial) in report.trials.withIndex()) {
            val sample = trial.measurement
            val (candidate,ev) = repo.verifiedInput(project,sample.proof)
            ensure((if (i == 0) candidate == base else candidate.parent == baseline) &&
                candidate.technology == base.technology && candidate.hash() == sample.revision &&
                repo.cas.decode<Intent>(candidate.artifact("intent.json").blob) == sample.intent &&
                Ppa.from(ev,candidate) == sample.metrics,Code.INTEGRITY) { "Experiment trial and inputs disagree" }
            if (base.artifacts.any { it.name == "layout.jelib" }) {
                while (true) {
                    val point = replay.next() ?: break
                    if (point.nWidth in 3..10 && point.pWidth in 3..10) break
                    replay.skipGeometry(point)
                }
            }
            replay.accept(sample)
        }
        val replayed = replay.report(report.environment)
        ensure(reportHash(replayed,legacy) == id,Code.INTEGRITY) {
            "Experiment replay and selection disagree"
        }
        return report
    }

    private fun reportHash(report: SearchReport, legacy: Boolean): String {
        if (!legacy) return Canonical.hash(report)
        val value = Canonical.codec.encodeToJsonElement(report).jsonObject
        val trials = value.getValue("trials").jsonArray.map { trial ->
            val measurement = trial.jsonObject.getValue("measurement").jsonObject
            val intent = measurement.getValue("intent").jsonObject
            ensure(!intent.getValue("hierarchical").jsonPrimitive.boolean,Code.INTEGRITY) { "Invalid legacy trial" }
            val flat = JsonObject(measurement + ("intent" to JsonObject(intent - "hierarchical")))
            JsonObject(trial.jsonObject + ("measurement" to flat))
        }
        return Canonical.hash(JsonObject(value + ("trials" to JsonArray(trials))))
    }
}
