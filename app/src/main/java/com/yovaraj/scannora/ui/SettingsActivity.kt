package com.yovaraj.scannora.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import com.yovaraj.scannora.R
import com.yovaraj.scannora.data.Filter
import com.yovaraj.scannora.data.Paper
import com.yovaraj.scannora.data.Prefs

/** Defaults for new scans, and who made the app. */
class SettingsActivity : Screen() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val body = column {
            setPadding(dp(16), dp(4), dp(16), dp(32))
            card(R.string.scanning) {
                toggle(R.string.set_auto, Prefs.auto) { Prefs.auto = it }
                toggle(R.string.set_grid, Prefs.grid) { Prefs.grid = it }
                toggle(R.string.set_level, Prefs.level) { Prefs.level = it }
                toggle(R.string.set_sound, Prefs.sound) { Prefs.sound = it }
                toggle(R.string.set_ocr, Prefs.ocr) { Prefs.ocr = it }
            }
            card(R.string.new_scans) {
                small(R.string.colours)
                addView(choices(listOf(
                    Filter.COLOR to getString(R.string.colour), Filter.GREY to getString(R.string.grey),
                    Filter.BW to getString(R.string.bw), Filter.ORIGINAL to getString(R.string.original),
                ), Prefs.filter) { Prefs.filter = it }, lin(MATCH, WRAP))
                small(R.string.paper)
                addView(choices(Paper.entries.map { it to if (it == Paper.AUTO) getString(R.string.paper_auto) else it.label }, Prefs.paper) { Prefs.paper = it }, lin(MATCH, WRAP))
                addView(slider(R.drawable.ic_enhance, getString(R.string.quality), 30, 100, Prefs.quality, { "$it%" }) { v, _ -> Prefs.quality = v }, lin(MATCH, WRAP) { topMargin = dp(8) })
            }
            card(R.string.about) {
                gravity = Gravity.CENTER_HORIZONTAL
                addView(ImageView(context).apply { setImageResource(R.drawable.ic_mark); background = round(0xFFFFFFFF.toInt(), 22, col(R.color.line)) }, lin(dp(88), dp(88)) { topMargin = dp(8) })
                addView(label(getString(R.string.app_name), 24f, bold = true), lin(WRAP, WRAP) { topMargin = dp(10) })
                addView(label(getString(R.string.tagline), 15f, col(R.color.soft)).apply { gravity = Gravity.CENTER })
                val version = packageManager.getPackageInfo(packageName, 0).versionName
                addView(label(getString(R.string.version, version), 13f, col(R.color.soft)), lin(WRAP, WRAP) { topMargin = dp(4) })
                addView(label(getString(R.string.made_by), 16f, bold = true), lin(WRAP, WRAP) { topMargin = dp(16); bottomMargin = dp(8) })
                link(R.drawable.ic_link, "linkedin.com/in/yovaraj", "https://www.linkedin.com/in/yovaraj")
                link(R.drawable.ic_mail, "yovaraj@gmail.com", "mailto:yovaraj@gmail.com")
                addView(button(R.string.coffee, true, R.drawable.ic_coffee) { go("https://buymeacoffee.com/yovaraj") }.apply {
                    background = pressable(0xFFB35F00.toInt(), 24)
                }, lin(MATCH, WRAP) { topMargin = dp(10) })
                addView(label(getString(R.string.privacy), 13f, col(R.color.soft)).apply { gravity = Gravity.CENTER }, lin(MATCH, WRAP) { topMargin = dp(16) })
                addView(label(getString(R.string.licences), 13f, col(R.color.soft)).apply { gravity = Gravity.CENTER }, lin(MATCH, WRAP) { topMargin = dp(10) })
            }
        }
        show(column {
            setBackgroundColor(col(R.color.bg))
            addView(bar(label(getString(R.string.settings), 18f, bold = true)), lin(MATCH, WRAP))
            addView(ScrollView(context).apply { addView(body) }, lin(MATCH, 0, 1f))
        })
    }

    private fun LinearLayout.card(title: Int, fill: LinearLayout.() -> Unit) {
        addView(label(getString(title), 14f, col(R.color.soft), true), lin(MATCH, WRAP) { setMargins(dp(4), dp(16), 0, dp(8)) })
        addView(column {
            background = round(col(R.color.card), 16, col(R.color.line))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            fill()
        }, lin(MATCH, WRAP))
    }

    private fun LinearLayout.small(s: Int) =
        addView(label(getString(s), 14f, col(R.color.soft)), lin(MATCH, WRAP) { topMargin = dp(8); bottomMargin = dp(6) })

    private fun LinearLayout.toggle(name: Int, on: Boolean, set: (Boolean) -> Unit) = addView(Switch(context).apply {
        setText(name)
        textSize = 15f
        setTextColor(col(R.color.ink))
        minHeight = dp(52)
        isChecked = on
        setOnCheckedChangeListener { _, v -> set(v) }
    }, lin(MATCH, WRAP))

    private fun LinearLayout.link(ic: Int, text: String, url: String) = addView(row {
        gravity = Gravity.CENTER
        minimumHeight = dp(48)
        background = pressable(0, 12)
        addView(icon(ic, col(R.color.accent)), lin(dp(20), dp(20)) { marginEnd = dp(10) })
        addView(label(text, 15f, col(R.color.accent)))
        setOnClickListener { go(url) }
    }, lin(MATCH, WRAP))

    private fun go(url: String) {
        try {
            startActivity(Intent(if (url.startsWith("mailto")) Intent.ACTION_SENDTO else Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            toast(url, true)
        }
    }
}
