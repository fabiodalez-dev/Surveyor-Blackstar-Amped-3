package com.example.amped3controller

import org.json.JSONArray
import org.json.JSONObject

/**
 * A setlist: songs in playing order, each pointing at a local preset, with a line of notes
 * ("capo 2", "solo at 2:10"). The stage screen walks it with big buttons or a footswitch.
 */
data class Setlist(val id: String, val name: String, val songs: List<Song>) {
    data class Song(val title: String, val presetId: String, val notes: String = "")

    fun json(): JSONObject = JSONObject().put("id", id).put("name", name)
        .put("songs", JSONArray(songs.map { JSONObject().put("title", it.title).put("preset", it.presetId).put("notes", it.notes) }))

    companion object {
        fun parseList(text: String): List<Setlist> {
            val a = JSONArray(text); require(a.length() <= 200)
            return (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                val s = o.getJSONArray("songs"); require(s.length() <= 300)
                Setlist(o.getString("id").take(40), o.getString("name").take(60), (0 until s.length()).map { j ->
                    val x = s.getJSONObject(j)
                    Song(x.getString("title").take(60), x.getString("preset").take(100), x.optString("notes").take(300))
                })
            }
        }
    }
}

/**
 * What changes from one guitar to the next: a single-coil Strat and a hot humbucker do not want
 * the same gain or the same top end. Applied on top of a preset when it is loaded, as offsets in
 * the pedal's own units, so the preset itself stays untouched.
 *
 * [gain] is added to AMP Gain (0..127); [bass], [middle], [treble], [presence] to the AMP tone
 * stack (0..127); [cabHigh] to the CabRig High EQ band (0..255, 12.75 steps per dB).
 */
data class GuitarProfile(val id: String, val name: String, val gain: Int = 0, val bass: Int = 0, val middle: Int = 0,
                         val treble: Int = 0, val presence: Int = 0, val cabHigh: Int = 0) {
    fun json(): JSONObject = JSONObject().put("id", id).put("name", name).put("gain", gain).put("bass", bass)
        .put("middle", middle).put("treble", treble).put("presence", presence).put("cabHigh", cabHigh)

    /** AMP offsets → values, already clamped, for a preset's stored values. */
    fun ampChanges(amp: List<Int>): Map<Int, Int> = listOf(0 to gain, 4 to bass, 5 to middle, 6 to treble, 8 to presence)
        .filter { it.second != 0 }.associate { (o, d) -> o to (amp[o] + d).coerceIn(0, 127) }
    fun cabChanges(cab: List<Int>): Map<Int, Int> = if (cabHigh == 0) emptyMap() else mapOf(81 to (cab[81] + cabHigh).coerceIn(0, 255))

    companion object {
        /** Starting points, not measurements: a player tunes them by ear. */
        val presets = listOf(
            GuitarProfile("single", "Single coil", gain = 6, treble = -4, presence = -4, cabHigh = -13),
            GuitarProfile("p90", "P-90", gain = 2, treble = -2),
            GuitarProfile("humbucker", "Humbucker", gain = -6, bass = -4, treble = 3),
            GuitarProfile("active", "Active (EMG)", gain = -12, bass = -6, middle = 4),
        )
        fun parseList(text: String): List<GuitarProfile> {
            val a = JSONArray(text); require(a.length() <= 50)
            fun clampAmp(v: Int) = v.coerceIn(-40, 40)
            return (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                GuitarProfile(o.getString("id").take(40), o.getString("name").take(40), clampAmp(o.optInt("gain")), clampAmp(o.optInt("bass")),
                    clampAmp(o.optInt("middle")), clampAmp(o.optInt("treble")), clampAmp(o.optInt("presence")), o.optInt("cabHigh").coerceIn(-80, 80))
            }
        }
    }
}
