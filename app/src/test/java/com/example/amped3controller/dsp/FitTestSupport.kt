package com.example.amped3controller.dsp

import java.io.File

/** The factory library straight from the asset, without the app's own loader. */
object FitTestSupport {
    private val cache by lazy {
        val objectPattern = Regex(
            """\{\s*"cab":\s*(\d+),\s*"mic":\s*(\d+),\s*"axis":\s*(\d+),\s*"header":\s*"([0-9a-f]+)",\s*"chunks":\s*\[(.*?)]\s*}""",
            RegexOption.DOT_MATCHES_ALL,
        )
        val chunkPattern = Regex(""""([0-9a-f]+)"""")
        objectPattern.findAll(File("src/main/assets/cab_profiles.json").readText()).associate { m ->
            "${m.groupValues[1]}:${m.groupValues[2]}:${m.groupValues[3]}" to CabProfile.decode(m.groupValues[4],
                chunkPattern.findAll(m.groupValues[5]).map { it.groupValues[1] }.toList())!!
        }
    }
    fun library(): Map<String, FloatArray> = cache
}
