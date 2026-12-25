package com.estudio.agentevoz

import android.accessibilityservice.AccessibilityService
import android.Manifest
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.app.SearchManager
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract.CommonDataKinds.Phone as PhoneData
import android.provider.ContactsContract.Data
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.security.MessageDigest

@Suppress("DEPRECATION")
class VoiceAgentService : AccessibilityService(), Phone {
    companion object {
        private const val WHATSAPP_MIME = "vnd.android.cursor.item/vnd.com.whatsapp.profile"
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

    override fun whatsappContacts(name: String) = contacts(name, WHATSAPP_MIME)
    override fun phoneContacts(name: String) = contacts(name, PhoneData.CONTENT_ITEM_TYPE)

    // La comparación de números es local. Solo se conserva la terminación si hay homónimos.
    private fun contacts(name: String, mime: String): List<Element>? {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        if (!ContactResolver.validQuery(name)) return emptyList()
        val result = mutableListOf<Element>()
        val dial = mime == PhoneData.CONTENT_ITEM_TYPE
        val numbers = mutableListOf<Pair<Element, String>>()
        val fields = arrayOf(Data._ID, Data.DISPLAY_NAME_PRIMARY, Data.DATA_VERSION)
        val projection = if (dial) fields + arrayOf(PhoneData.NORMALIZED_NUMBER, PhoneData.NUMBER) else fields
        contentResolver.query(Data.CONTENT_URI, projection,
            "${Data.MIMETYPE} = ?", arrayOf(mime), "${Data.DISPLAY_NAME_PRIMARY} ASC, ${Data._ID} ASC")
            ?.use { rows ->
                while (rows.moveToNext()) {
                    val label = rows.getString(1)?.trim() ?: continue
                    val item = Element(label, rows.getLong(0).toString(), rowVersion = rows.getLong(2))
                    if (ContactResolver.matches(name, listOf(item)).isEmpty()) continue
                    if (dial) {
                        val number = rows.getString(3)?.takeIf { it.isNotBlank() } ?: rows.getString(4).orEmpty()
                        numbers += item to number.replace(Regex("[() .-]"), "")
                    } else {
                        result += item
                        if (result.size > 3) break
                    }
                }
            } ?: return null
        return if (dial) ContactResolver.dialOptions(numbers) else result
    }

    private fun contactIntent(action: Action): Intent? {
        val id = action.id.toLongOrNull() ?: return null
        val chat = action.command.kind == Kind.WHATSAPP_CHAT
        val mime = if (chat) WHATSAPP_MIME else PhoneData.CONTENT_ITEM_TYPE
        val current = contacts(action.command.target, mime) ?: return null
        if (current != action.contacts) return null
        val item = current.singleOrNull { it.path == action.id && it.label == action.label } ?: return null
        val uri = ContentUris.withAppendedId(Data.CONTENT_URI, id)
        if (chat) return Intent(Intent.ACTION_VIEW).setPackage(WHATSAPP).setDataAndType(uri, mime)
        val number = contentResolver.query(uri, arrayOf(PhoneData.NUMBER, Data.MIMETYPE, Data.DATA_VERSION),
            null, null, null)?.use {
            if (it.moveToFirst() && it.getString(1) == mime && it.getLong(2) == item.rowVersion)
                it.getString(0) else null
        } ?: return null
        val digits = number.replace(Regex("[() .-]"), "")
        if (!digits.matches(Regex("\\+?[0-9]{5,15}"))) return null
        return Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", digits, null))
    }

    private fun destination(action: Action): Intent? = when (action.command.kind) {
        Kind.OPEN_APP -> packageManager.getLaunchIntentForPackage(action.id)
        Kind.WHATSAPP_CHAT, Kind.DIAL_CONTACT -> contactIntent(action)
        Kind.YOUTUBE_SEARCH -> Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube")
            .putExtra(SearchManager.QUERY, action.command.target)
        Kind.DIRECTIONS -> Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/dir/")
            .buildUpon().appendQueryParameter("api", "1").appendQueryParameter("destination", action.command.target).build())
            .setPackage("com.google.android.apps.maps")
        Kind.MAP_SEARCH -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(action.command.target)}"))
            .setPackage("com.google.android.apps.maps")
        Kind.CALENDAR -> Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(
            CalendarContract.CONTENT_URI.buildUpon().appendPath("time").build(), System.currentTimeMillis()))
        Kind.ALARMS -> Intent(AlarmClock.ACTION_SHOW_ALARMS)
        Kind.WIFI -> Intent(Settings.ACTION_WIFI_SETTINGS)
        Kind.BLUETOOTH -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        Kind.SOUND -> Intent(Settings.ACTION_SOUND_SETTINGS)
        Kind.DISPLAY -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
        else -> null
    }

    override fun execute(action: Action, expected: Screen, stillValid: () -> Boolean): Boolean {
        val launch = destination(action)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return inspect(action.id) { current, button ->
            if (instance !== this || !ActionValidator.unchanged(expected, current) || !stillValid()) return@inspect false
            when (action.command.kind) {
                Kind.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
                Kind.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
                Kind.PROFILE_TAB, Kind.OPEN_CHAT, Kind.CLICK -> current.complete && !current.protected &&
                    (action.command.kind != Kind.PROFILE_TAB || ActionValidator.profileTab(current)?.path == action.id) &&
                    current.elements.any { it.path == action.id && it.label == action.label } &&
                    button != null && button.refresh() && button.isVisibleToUser && button.isEnabled &&
                    button.isClickable && stillValid() && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                else -> if (launch == null || (action.command.kind == Kind.OPEN_APP && current.app == action.id)) false
                    else try {
                        startActivity(launch)
                        true
                    } catch (_: android.content.ActivityNotFoundException) { false }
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
        val instagram = root.packageName?.toString() == INSTAGRAM
        var budget = if (instagram) 450 else 220
        val digest = MessageDigest.getInstance("SHA-256")
        fun walk(node: AccessibilityNodeInfo, key: String, parent: String?, depth: Int, inTabs: Boolean = false) {
            val visible = node.isVisibleToUser
            val enabled = node.isEnabled && visible && !node.isEditable && !node.isPassword
            val button = if (!enabled) null else if (node.isClickable) key else parent
            val resource = if (instagram) node.viewIdResourceName.orEmpty().substringAfter("$INSTAGRAM:id/", "") else ""
            val tabs = inTabs || (instagram && (resource in setOf(
                "tab_bar", "tab_bar_container", "bottom_tab_bar", "bottom_navigation", "bottom_navigation_view",
                "tab_bar_layout", "navigation_bar"
            ) || node.className?.toString() in setOf("android.widget.TabWidget", "com.google.android.material.tabs.TabLayout")))
            if (button == key && key == path) selected = AccessibilityNodeInfo.obtain(node)
            if (visible) {
                val rect = Rect().also(node::getBoundsInScreen).flattenToString()
                val text = node.text?.toString().orEmpty().trim()
                val description = node.contentDescription?.toString().orEmpty().trim()
                if (node.isPassword || SafetyManager.forbidden("$text $description")) protected = true
                // Incluir cambios de borrador sin conservar el texto de campos editables.
                digest.update("$key:$rect:${node.viewIdResourceName}:$button:${node.isChecked}:${text.length}:$text:$description".toByteArray())
                val isProfile = instagram && node.packageName?.toString() == INSTAGRAM && button != null &&
                    ActionValidator.isProfileControl(resource, tabs, description, text)
                val label = if (isProfile) "Perfil" else text.ifEmpty { description }
                if (!node.isPassword && !node.isEditable && label.isNotEmpty()) {
                    labels += Element(label.take(150), button?.takeIf { label.length <= 100 }, rect, isProfile, node.isSelected)
                }
            }
            for (i in 0 until node.childCount) {
                if (--budget <= 0 || depth >= 32) {
                    complete = false
                    break
                }
                val child = node.getChild(i)
                if (child == null) complete = false
                else try { walk(child, "$key/$i", button, depth + 1, tabs) } finally { child.recycle() }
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
