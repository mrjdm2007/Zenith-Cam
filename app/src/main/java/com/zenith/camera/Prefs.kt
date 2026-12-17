package com.zenith.camera

import android.content.Context
import android.content.SharedPreferences

/** Local, per-lens settings storage. */
object Prefs {
    private lateinit var sp: SharedPreferences
    fun init(c: Context) { sp = c.getSharedPreferences("zenith", Context.MODE_PRIVATE) }
    fun key(l: Lens) = "${l.front}_${l.physicalId ?: l.logicalId}"
    fun int(k: String, d: Int) = sp.getInt(k, d)
    fun put(k: String, v: Int) = sp.edit().putInt(k, v).apply()
    fun str(k: String, d: String) = sp.getString(k, d) ?: d
    fun putStr(k: String, v: String) = sp.edit().putString(k, v).apply()
    fun fps(l: Lens) = sp.getInt("fps_${key(l)}", 30)
    fun setFps(l: Lens, v: Int) = sp.edit().putInt("fps_${key(l)}", v).apply()
}
