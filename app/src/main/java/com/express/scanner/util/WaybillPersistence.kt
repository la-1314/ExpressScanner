package com.express.scanner.util

import android.content.Context
import android.content.SharedPreferences
import com.express.scanner.model.Waybill
import org.json.JSONArray
import org.json.JSONObject

/**
 * 运单列表持久化（SharedPreferences + JSON）。
 *
 * 规则：
 *  - 未全部扫完 → 退出重进保留状态（含取件码）
 *  - 已全部扫完 → 退出重进自动清空，全新开始
 *  - 手动「清空」→ 立即清除持久化数据
 */
object WaybillPersistence {

    private const val PREF_NAME = "waybill_session"
    private const val KEY_ITEMS = "items"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    /** 保存当前运单列表 */
    fun save(context: Context, items: List<Waybill>) {
        val arr = JSONArray()
        for (w in items) {
            val obj = JSONObject().apply {
                put("number", w.number)
                put("carrier", w.carrier ?: "")
                put("scanned", w.scanned)
                put("scanTime", w.scanTime)
                put("pickupCode", w.pickupCode ?: "")
            }
            arr.put(obj)
        }
        prefs(context).edit().putString(KEY_ITEMS, arr.toString()).apply()
    }

    /**
     * 加载上次保存的运单列表。
     * 返回 null 表示全新开始（无数据 / 全部已扫完）。
     */
    fun load(context: Context): List<Waybill>? {
        val json = prefs(context).getString(KEY_ITEMS, null) ?: return null
        return try {
            val arr = JSONArray(json)
            val list = mutableListOf<Waybill>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    Waybill(
                        number = obj.getString("number"),
                        carrier = obj.optString("carrier").ifEmpty { null },
                        scanned = obj.getBoolean("scanned"),
                        scanTime = obj.getLong("scanTime"),
                        pickupCode = obj.optString("pickupCode").ifEmpty { null }
                    )
                )
            }
            // 全部已扫完 → 不恢复，全新开始
            if (list.isNotEmpty() && list.all { it.scanned }) return null
            list.ifEmpty { null }
        } catch (e: Exception) {
            null
        }
    }

    /** 清除持久化数据 */
    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_ITEMS).apply()
    }
}
