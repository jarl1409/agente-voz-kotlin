package com.estudio.agentevoz

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.Normalizer
import java.util.Locale

data class AppOpenResult(
    val opened: Boolean,
    val requestedName: String,
    val openedName: String? = null,
    val suggestions: List<String> = emptyList()
)

class VoiceAgentService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: VoiceAgentService? = null
        val isRunning: Boolean get() = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        serviceInfo = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.DEFAULT
            notificationTimeout = 200
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intencionalmente vacío: no se consulta al LLM en cada evento.
        // La lectura de pantalla y las acciones se ejecutan solo bajo demanda.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun getScreenSummary(maxNodes: Int = 60): String {
        val root = rootInActiveWindow ?: return "No hay pantalla visible."
        val sb = StringBuilder()
        val seen = HashSet<String>()
        root.dfs(maxNodes) { node ->
            val label = node.labelText()
            if (!label.isNullOrBlank() && seen.add(label.lowercase(Locale.ROOT))) {
                val tag = if (node.isClickable) "[BOTÓN]" else "[TEXTO]"
                sb.append(tag).append(' ').append(label).append('\n')
            }
        }
        root.recycle()
        return if (sb.isEmpty()) "Pantalla sin elementos legibles." else sb.toString().trim()
    }

    /** Resumen corto para leer después de una acción: título y hasta dos botones. */
    fun getSpeakableSummary(maxButtons: Int = 2): String {
        val root = rootInActiveWindow ?: return "No pude leer la pantalla nueva."
        var title: String? = null
        val buttons = mutableListOf<String>()
        val seen = HashSet<String>()
        root.dfs(60) { node ->
            val label = node.labelText()
            if (label.isNotBlank() && seen.add(label.lowercase(Locale.ROOT))) {
                if (!node.isClickable && title == null) {
                    title = label
                } else if (node.isClickable && buttons.size < maxButtons) {
                    buttons.add(label)
                }
            }
        }
        root.recycle()

        val parts = buildList {
            title?.let { add(it) }
            addAll(buttons)
        }
        return if (parts.isEmpty()) {
            "No encontré texto legible en la pantalla nueva."
        } else {
            parts.joinToString(". ") + "."
        }
    }

    fun clickByText(target: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val result = findAndClick(root, target)
        root.recycle()
        return result
    }

    private fun findAndClick(root: AccessibilityNodeInfo, target: String): Boolean {
        val nodes = root.findAccessibilityNodeInfosByText(target)
        for (node in nodes) {
            var current: AccessibilityNodeInfo? = node
            while (current != null) {
                if (current.isClickable) {
                    val ok = current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    current.recycle()
                    return ok
                }
                val parent = current.parent
                current.recycle()
                current = parent
            }
        }
        return false
    }

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun openAppByName(context: Context, appName: String): AppOpenResult {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        var query = normalizeAppName(appName)
        val commandPrefix = listOf("abre ", "abrir ").firstOrNull { query.startsWith(it) }
        if (commandPrefix != null) query = query.removePrefix(commandPrefix)
        val appPrefix = listOf(
            "la aplicacion de ", "la aplicacion ", "aplicacion de ", "aplicacion ", "la app "
        ).firstOrNull { query.startsWith(it) }
        if (appPrefix != null) query = query.removePrefix(appPrefix)
        val apps = pm.queryIntentActivities(intent, 0)
            .mapNotNull { info ->
                val packageName = info.activityInfo?.packageName ?: return@mapNotNull null
                val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
                val normalizedLabel = normalizeAppName(label)
                if (normalizedLabel.isBlank()) null else LauncherApp(packageName, label, normalizedLabel)
            }
            .distinctBy { it.packageName }

        if (query.isBlank()) {
            return AppOpenResult(
                opened = false,
                requestedName = appName,
                suggestions = apps.map { it.label }.distinct().sorted().take(3)
            )
        }

        val fuzzyMatches = apps.map { it to appSimilarity(query, it.normalizedName) }
            .sortedByDescending { it.second }
        val bestFuzzy = fuzzyMatches.firstOrNull()?.takeIf { (app, score) ->
            score >= 82 && (fuzzyMatches.size == 1 || score - fuzzyMatches[1].second >= 8)
        }?.first

        val match = apps.filter { it.normalizedName == query }.minByOrNull { it.label.length }
            ?: apps.filter { it.normalizedName.startsWith(query) }
                .minByOrNull { it.normalizedName.length }
            ?: apps.filter { it.normalizedName.contains(query) }
                .minByOrNull { it.normalizedName.length }
            ?: apps.filter { query.contains(it.normalizedName) }
                .minByOrNull { query.length - it.normalizedName.length }
            ?: bestFuzzy

        if (match == null) {
            return AppOpenResult(
                opened = false,
                requestedName = appName,
                suggestions = findAppSuggestions(query, apps)
            )
        }

        val launch = pm.getLaunchIntentForPackage(match.packageName)
            ?: return AppOpenResult(false, appName, suggestions = findAppSuggestions(query, apps))
        return try {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            AppOpenResult(true, appName, match.label)
        } catch (_: Exception) {
            AppOpenResult(false, appName, suggestions = findAppSuggestions(query, apps))
        }
    }

    private fun findAppSuggestions(query: String, apps: List<LauncherApp>): List<String> {
        if (apps.isEmpty()) return emptyList()
        val ranked = apps.map { app -> app to appSimilarity(query, app.normalizedName) }
            .filter { it.second >= 25 }
            .sortedByDescending { it.second }
            .map { it.first.label }
            .distinct()
            .take(3)
        return ranked.ifEmpty { apps.map { it.label }.distinct().sorted().take(3) }
    }

    private fun appSimilarity(query: String, label: String): Int {
        if (query.isBlank() || label.isBlank()) return 0
        val queryWords = query.split(' ').filter(String::isNotBlank).toSet()
        val labelWords = label.split(' ').filter(String::isNotBlank).toSet()
        val sharedWords = queryWords.intersect(labelWords).size
        val longest = maxOf(query.length, label.length)
        val distance = levenshteinDistance(query, label)
        val editScore = ((longest - distance).coerceAtLeast(0) * 100) / longest
        return sharedWords * 100 + editScore
    }

    private fun levenshteinDistance(first: String, second: String): Int {
        var previous = IntArray(second.length + 1) { it }
        for (i in first.indices) {
            val current = IntArray(second.length + 1)
            current[0] = i + 1
            for (j in second.indices) {
                val cost = if (first[i] == second[j]) 0 else 1
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + cost
                )
            }
            previous = current
        }
        return previous[second.length]
    }

    private fun normalizeAppName(value: String): String {
        val decomposed = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return decomposed
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
    }

    private data class LauncherApp(
        val packageName: String,
        val label: String,
        val normalizedName: String
    )
}

private fun AccessibilityNodeInfo.labelText(): String =
    text?.toString()?.trim()?.takeIf { it.isNotBlank() }
        ?: contentDescription?.toString()?.trim().orEmpty()

private fun AccessibilityNodeInfo.dfs(maxNodes: Int, visit: (AccessibilityNodeInfo) -> Unit) {
    var visited = 0
    fun walk(node: AccessibilityNodeInfo) {
        if (visited >= maxNodes) return
        visit(node)
        visited++
        for (i in 0 until node.childCount) {
            if (visited >= maxNodes) break
            val child = node.getChild(i) ?: continue
            walk(child)
            child.recycle()
        }
    }
    walk(this)
}
