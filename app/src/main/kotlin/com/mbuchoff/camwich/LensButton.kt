package com.mbuchoff.camwich

import org.json.JSONObject

internal data class LensButton(val id: String, val label: String, val zoom: Float) {
    companion object {
        fun from(json: JSONObject): LensButton {
            val video = json.getJSONObject("video")
            val height = video.getInt("h")
            val fps = video.getInt("fps")
            val label = json.getString("label")
            val mode = when {
                fps < 30 -> "$label · ${height}p${fps}"
                height < 1080 -> "$label · ${height}p"
                else -> label
            }
            return LensButton(json.getString("id"), mode, json.getDouble("zoom").toFloat())
        }
    }
}
