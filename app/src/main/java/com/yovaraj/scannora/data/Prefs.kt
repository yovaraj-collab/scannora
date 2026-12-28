package com.yovaraj.scannora.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** Settings, with the defaults a first-time user gets. */
object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(c: Context) {
        sp = c.getSharedPreferences("settings", Context.MODE_PRIVATE)
    }

    var auto by bool("auto", true)
    var grid by bool("grid", false)
    var level by bool("level", true)
    var sound by bool("sound", true)
    var ocr by bool("ocr", true)
    var flash by int("flash", 0)
    var quality by int("quality", 80)

    var paper: Paper
        get() = Paper.of(sp.getString("paper", null))
        set(v) = sp.edit().putString("paper", v.id).apply()

    var filter: Filter
        get() = Filter.of(sp.getString("filter", null))
        set(v) = sp.edit().putString("filter", v.id).apply()

    var sortByName by bool("sortByName", false)

    /** Saved signatures as SIGN marks, newest first. */
    var signatures: List<Mark>
        get() = JSONArray(sp.getString("signatures", "[]")).let { a -> List(a.length()) { Mark.from(a.getJSONObject(it)) } }
        set(v) = sp.edit().putString("signatures", JSONArray().also { a -> v.forEach { a.put(it.toJson()) } }.toString()).apply()

    private fun bool(key: String, default: Boolean) = object : ReadWriteProperty<Prefs, Boolean> {
        override fun getValue(thisRef: Prefs, property: KProperty<*>) = sp.getBoolean(key, default)
        override fun setValue(thisRef: Prefs, property: KProperty<*>, value: Boolean) = sp.edit().putBoolean(key, value).apply()
    }

    private fun int(key: String, default: Int) = object : ReadWriteProperty<Prefs, Int> {
        override fun getValue(thisRef: Prefs, property: KProperty<*>) = sp.getInt(key, default)
        override fun setValue(thisRef: Prefs, property: KProperty<*>, value: Int) = sp.edit().putInt(key, value).apply()
    }
}
