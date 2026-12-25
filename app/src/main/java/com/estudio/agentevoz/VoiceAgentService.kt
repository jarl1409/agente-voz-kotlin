package com.estudio.agentevoz

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.security.MessageDigest

@Suppress("DEPRECATION")
class VoiceAgentService : AccessibilityService(), Phone {
    companion object {
        @Volatile var instance: VoiceAgentService? = null
            private set
        val isRunning get() = instance != null
    }

    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun apps(): List<App> {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(query, 0).map {
            App(it.loadLabel(packageManager).toString(), it.activityInfo.packageName)
        }.distinctBy { it.packageName }
    }

    override fun screen() = inspect(null) { snapshot, _ -> snapshot }

    override fun execute(action: Action, expected: Screen, stillValid: () -> Boolean): Boolean {
        val launch = if (action.command.kind == Kind.OPEN_APP) {
            packageManager.getLaunchIntentForPackage(action.id)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ?: return false
        } else null
        return inspect(action.id) { current, button ->
            if (instance !== this || !ActionValidator.unchanged(expected, current) || !stillValid()) return@inspect false
            when (action.command.kind) {
                Kind.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
                Kind.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
                Kind.OPEN_APP -> if (current.app == action.id) false else {
                    startActivity(requireNotNull(launch))
                    true
                }
                Kind.OPEN_CHAT, Kind.CLICK -> current.complete && !current.protected &&
                    current.elements.any { it.path == action.id && it.label == action.label } &&
                    button != null && button.refresh() && button.isVisibleToUser && button.isEnabled &&
                    button.isClickable && stillValid() && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                else -> false
            }
        } ?: false
    }

    // Conservar solo la copia del nodo que se va a pulsar, durante la validación final.
    private fun <T> inspect(path: String?, use: (Screen, AccessibilityNodeInfo?) -> T): T? {
        if (instance !== this) return null
        val root = rootInActiveWindow ?: return null
        val labels = mutableListOf<Element>()
        var selected: AccessibilityNodeInfo? = null
        var protected = false
        var complete = true
        var budget = 220
        val digest = MessageDigest.getInstance("SHA-256")
        fun walk(node: AccessibilityNodeInfo, key: String, parent: String?, depth: Int) {
            val visible = node.isVisibleToUser
            val enabled = node.isEnabled && visible && !node.isEditable && !node.isPassword
            val button = if (!enabled) null else if (node.isClickable) key else parent
            if (button == key && key == path) selected = AccessibilityNodeInfo.obtain(node)
            if (visible) {
                val rect = Rect().also(node::getBoundsInScreen).flattenToString()
                val text = node.text?.toString().orEmpty().trim()
                val description = node.contentDescription?.toString().orEmpty().trim()
                if (node.isPassword || SafetyManager.forbidden("$text $description")) protected = true
                // Incluir cambios de borrador sin conservar el texto de campos editables.
                digest.update("$key:$rect:${node.viewIdResourceName}:$button:${node.isChecked}:${text.length}:$text:$description".toByteArray())
                val label = text.ifEmpty { description }
                if (!node.isPassword && !node.isEditable && label.isNotEmpty()) {
                    labels += Element(label.take(150), button?.takeIf { label.length <= 100 }, rect)
                }
            }
            for (i in 0 until node.childCount) {
                if (--budget <= 0 || depth >= 32) {
                    complete = false
                    break
                }
                val child = node.getChild(i)
                if (child == null) complete = false
                else try { walk(child, "$key/$i", button, depth + 1) } finally { child.recycle() }
            }
        }
        return try {
            walk(root, "r", null, 0)
            val app = root.packageName?.toString() ?: return null
            val screen = Screen(app, root.windowId, if (protected) emptyList() else labels,
                protected, complete, digest.digest().contentToString())
            use(screen, selected)
        } finally {
            selected?.recycle()
            root.recycle()
        }
    }
}
