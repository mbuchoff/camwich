package com.mbuchoff.camwich

import org.json.JSONObject

internal data class LensButton(val id: String, val label: String, val zoom: Float) {
    companion object {
        fun from(json: JSONObject): LensButton {
            val height = json.getJSONObject("video").getInt("h")
            val label = json.getString("label")
            return LensButton(json.getString("id"), if (height < 1080) "$label · ${height}p" else label, json.getDouble("zoom").toFloat())
        }
    }
}
