package com.estudio.agentevoz

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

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
        var count = 0
        root.dfs { node ->
            if (count >= maxNodes) return@dfs
            val text = node.text?.toString()?.trim()
            val desc = node.contentDescription?.toString()?.trim()
            val label = text ?: desc
            if (!label.isNullOrBlank() && seen.add(label)) {
                val tag = if (node.isClickable) "[BOTÓN]" else "[TEXTO]"
                sb.append(tag).append(' ').append(label).append('\n')
                count++
            }
        }
        root.recycle()
        return if (sb.isEmpty()) "Pantalla sin elementos legibles." else sb.toString().trim()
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

    fun openAppByName(context: Context, appName: String): Boolean {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
        val target = apps.firstOrNull { info ->
            info.loadLabel(pm).toString().equals(appName, ignoreCase = true)
        } ?: return false
        val launch = pm.getLaunchIntentForPackage(target.activityInfo.packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return true
    }
}

private fun AccessibilityNodeInfo.dfs(visit: (AccessibilityNodeInfo) -> Unit) {
    visit(this)
    for (i in 0 until childCount) {
        val child = getChild(i) ?: continue
        child.dfs(visit)
        child.recycle()
    }
}
