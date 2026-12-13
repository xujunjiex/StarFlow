package com.moe.starflow.verify

import android.app.Activity
import android.content.res.Resources
import android.view.View
import android.view.ViewGroup
import android.widget.Checkable
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.tabs.TabLayout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

/**
 * Captures observable proof artifacts for user-facing verification journeys:
 * - step-by-step action timeline (`timeline.json`, `timeline.md`)
 * - Android view-hierarchy snapshots (`view-tree-<step>.txt`)
 * - independent persisted-state snapshots (`state-<step>.json`)
 * - machine-readable run verdict (`summary.json`)
 */
class JourneyEvidenceWriter(
    private val featureId: String,
    private val entryPoint: String,
    private val runId: String,
    private val featureDir: File,
) {
    private val steps = mutableListOf<JSONObject>()
    private val artifactFiles = mutableListOf<String>()
    private val startedAt = Instant.now().toString()

    init {
        featureDir.mkdirs()
    }

    fun recordStep(
        stepId: String,
        action: String,
        handle: String,
        observed: String,
        passed: Boolean = true,
    ) {
        steps += JSONObject().apply {
            put("index", steps.size + 1)
            put("step_id", stepId)
            put("timestamp", Instant.now().toString())
            put("action", action)
            put("handle", handle)
            put("observed", observed)
            put("passed", passed)
        }
    }

    fun captureViewTree(stepId: String, activity: Activity): File {
        val out = File(featureDir, "view-tree-$stepId.txt")
        val root = activity.window?.decorView
        val content = buildString {
            appendLine("# View Tree Snapshot")
            appendLine("feature: $featureId")
            appendLine("step: $stepId")
            appendLine("activity: ${activity.javaClass.name}")
            appendLine("captured_at: ${Instant.now()}")
            appendLine()
            if (root == null) {
                appendLine("<no decorView>")
            } else {
                dumpView(root, activity.resources, 0, this)
            }
        }
        out.writeText(content, Charsets.UTF_8)
        registerArtifact(out)
        return out
    }

    fun captureState(stepId: String, state: JSONObject): File {
        val out = File(featureDir, "state-$stepId.json")
        val envelope = JSONObject().apply {
            put("feature", featureId)
            put("step", stepId)
            put("captured_at", Instant.now().toString())
            put("state", state)
        }
        out.writeText(envelope.toString(2) + "\n", Charsets.UTF_8)
        registerArtifact(out)
        return out
    }

    fun finish(passed: Boolean, failureReason: String? = null): File {
        val timelineJson = File(featureDir, "timeline.json")
        val timelineArray = JSONArray().apply { steps.forEach { put(it) } }
        timelineJson.writeText(timelineArray.toString(2) + "\n", Charsets.UTF_8)
        registerArtifact(timelineJson)

        val timelineMd = File(featureDir, "timeline.md")
        val md = buildString {
            appendLine("# Verification Timeline: `$featureId`")
            appendLine()
            appendLine("- **Run ID**: `$runId`")
            appendLine("- **Entry point**: `$entryPoint`")
            appendLine("- **Status**: ${if (passed) "PASS" else "FAIL"}")
            if (failureReason != null) {
                appendLine("- **Failure**: $failureReason")
            }
            appendLine()
            appendLine("| # | Step | Action | Handle | Observed | Result |")
            appendLine("|---|---|---|---|---|---|")
            for (s in steps) {
                val res = if (s.getBoolean("passed")) "PASS" else "FAIL"
                appendLine(
                    "| ${s.getInt("index")} | `${s.getString("step_id")}` | " +
                        "${escapeCell(s.getString("action"))} | " +
                        "`${escapeCell(s.getString("handle"))}` | " +
                        "${escapeCell(s.getString("observed"))} | $res |"
                )
            }
        }
        timelineMd.writeText(md, Charsets.UTF_8)
        registerArtifact(timelineMd)

        val summaryFile = File(featureDir, "summary.json")
        val summary = JSONObject().apply {
            put("feature_id", featureId)
            put("entry_point", entryPoint)
            put("run_id", runId)
            put("target", "robolectric-sdk34-stand-in")
            put("started_at", startedAt)
            put("finished_at", Instant.now().toString())
            put("passed", passed)
            if (failureReason != null) put("failure_reason", failureReason)
            put("step_count", steps.size)
            put("artifacts", JSONArray().apply { artifactFiles.distinct().forEach { put(it) } })
        }
        summaryFile.writeText(summary.toString(2) + "\n", Charsets.UTF_8)
        return summaryFile
    }

    private fun registerArtifact(file: File) {
        artifactFiles += file.name
    }

    private fun escapeCell(raw: String): String =
        raw.replace("\r", " ").replace("\n", " ").replace("|", "\\|")

    private fun dumpView(view: View, resources: Resources, depth: Int, out: StringBuilder) {
        val indent = "  ".repeat(depth)
        val idName = resolveIdName(view.id, resources)
        val vis = when (view.visibility) {
            View.VISIBLE -> "VISIBLE"
            View.INVISIBLE -> "INVISIBLE"
            View.GONE -> "GONE"
            else -> view.visibility.toString()
        }
        val attrs = mutableListOf<String>()
        if (idName != null) attrs += "id=$idName"
        attrs += "vis=$vis"
        if (!view.isEnabled) attrs += "disabled"
        if (view.isSelected) attrs += "selected"
        if (view is Checkable && view.isChecked) attrs += "checked"
        if (view is TextView) {
            val txt = view.text?.toString()?.trim().orEmpty()
            if (txt.isNotEmpty()) {
                val clipped = if (txt.length > 80) txt.take(80) + "..." else txt
                attrs += "text=\"${clipped.replace("\n", "\\n")}\""
            }
        }
        val desc = view.contentDescription?.toString()?.trim().orEmpty()
        if (desc.isNotEmpty()) attrs += "desc=\"$desc\""
        if (view is BottomNavigationView) {
            attrs += "selectedItem=${resolveIdName(view.selectedItemId, resources) ?: view.selectedItemId}"
        }
        if (view is TabLayout) {
            val selectedTab = view.getTabAt(view.selectedTabPosition)?.text?.toString()
            attrs += "selectedTab=${view.selectedTabPosition}(${selectedTab ?: ""})"
        }
        if (view is RecyclerView) {
            attrs += "items=${view.adapter?.itemCount ?: 0}"
        }
        out.appendLine("$indent${view.javaClass.simpleName} [${attrs.joinToString(", ")}]")
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                dumpView(view.getChildAt(i), resources, depth + 1, out)
            }
        }
    }

    private fun resolveIdName(id: Int, resources: Resources): String? {
        if (id == View.NO_ID || id == 0) return null
        return runCatching { "@id/${resources.getResourceEntryName(id)}" }.getOrNull()
    }
}
