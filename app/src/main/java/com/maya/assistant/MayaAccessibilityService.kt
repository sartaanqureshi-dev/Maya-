package com.maya.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class MayaAccessibilityService : AccessibilityService() {
        companion object { var instance: MayaAccessibilityService? = null }

            override fun onServiceConnected() { super.onServiceConnected(); instance = this }
                override fun onUnbind(intent: Intent?): Boolean { instance = null; return super.onUnbind(intent) }
                    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
                        override fun onInterrupt() {}

                            fun doGlobal(action: Int): Boolean = performGlobalAction(action)
                                fun lockNow(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) else false
                                    fun shotNow(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT) else false

                                        fun closeApp() {
                                                    val h = Handler(Looper.getMainLooper())
                                                            h.post { performGlobalAction(GLOBAL_ACTION_RECENTS) }
                                                                    h.postDelayed({
                                                                                    val dm = resources.displayMetrics
                                                                                                val path = Path().apply { moveTo(dm.widthPixels / 2f, dm.heightPixels * 0.58f); lineTo(dm.widthPixels / 2f, dm.heightPixels * 0.12f) }
                                                                                                            dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 220)).build(), null, null)
                                                                    }, 450)
                                                                            h.postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, 950)
                                        }

                                            fun scroll(down: Boolean): Boolean {
                                                        val dm = resources.displayMetrics
                                                                val x = dm.widthPixels / 2f
                                                                        val y1 = if (down) dm.heightPixels * 0.72f else dm.heightPixels * 0.30f
                                                                                val y2 = if (down) dm.heightPixels * 0.28f else dm.heightPixels * 0.75f
                                                                                        val path = Path().apply { moveTo(x, y1); lineTo(x, y2) }
                                                                                                return dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 320)).build(), null, null)
                                            }

                                                fun clickText(target: String): Boolean {
                                                            val root = rootInActiveWindow ?: return false
                                                                    val q = target.trim().lowercase(); if (q.isEmpty()) return false
                                                                            fun findAndClick(n: AccessibilityNodeInfo?): Boolean {
                                                                                            if (n == null) return false
                                                                                                        val t = n.text?.toString()?.lowercase() ?: ""
                                                                                                                    val d = n.contentDescription?.toString()?.lowercase() ?: ""
                                                                                                                                if (t.contains(q) || d.contains(q)) {
                                                                                                                                                    var cur: AccessibilityNodeInfo? = n
                                                                                                                                                                    while (cur != null) {
                                                                                                                                                                                            if (cur.isClickable) { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK); return true }
                                                                                                                                                                                                                cur = cur.parent
                                                                                                                                                                    }
                                                                                                                                }
                                                                                                                                            for (i in 0 until n.childCount) { if (findAndClick(n.getChild(i))) return true }
                                                                                                                                                        return false
                                                                            }
                                                                                    return findAndClick(root)
                                                }

                                                    fun typeText(txt: String): Boolean {
                                                                val root = rootInActiveWindow ?: return false
                                                                        fun findEdit(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                                                                                        if (n == null) return null
                                                                                                    if (n.isEditable || (n.className?.toString()?.contains("EditText") == true)) return n
                                                                                                                for (i in 0 until n.childCount) { findEdit(n.getChild(i))?.let { return it } }
                                                                                                                            return null
                                                                        }
                                                                                val box = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findEdit(root) ?: return false
                                                                                        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, txt) }
                                                                                                return box.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                                                    }

                                                        fun readScreen(): String {
                                                                    val root = rootInActiveWindow ?: return "Screen blank ya locked hai."
                                                                            val sb = StringBuilder()
                                                                                    fun walk(n: AccessibilityNodeInfo?) {
                                                                                                    if (n == null || sb.length > 1100) return
                                                                                                                val txt = n.text?.toString()?.trim() ?: n.contentDescription?.toString()?.trim() ?: ""
                                                                                                                            if (txt.isNotEmpty()) sb.append(txt).append(" | ")
                                                                                                                                        for (i in 0 until n.childCount) walk(n.getChild(i))
                                                                                    }
                                                                                            walk(root)
                                                                                                    return sb.toString().ifBlank { "Screen par koi readable text nahi mila." }
                                                        }
}

                                                                                                                                                                    }
                                                                                                                                }
                                                                    })
                                        }
}