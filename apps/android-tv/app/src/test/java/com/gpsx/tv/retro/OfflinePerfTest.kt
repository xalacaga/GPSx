package com.gpsx.tv.retro

import org.junit.Test
import kotlin.system.measureNanoTime

class OfflinePerfTest {
    @Test fun replay() {
        for (size in listOf(1000, 10000, 50000)) {
            val system = RetroSystem.MEGADRIVE
            val games = List(size) { RetroGame(system, listOf("g$it"), "Mega Game " + (it * 7919 % size)) }
            val shelves = listOf(RetroShelf(system, "md", games))
            lateinit var index: List<RetroSearch.Entry>
            val build = measureNanoTime { index = RetroSearch.index(shelves) }
            val times = List(35) {
                measureNanoTime { check(RetroSearch.search(index, "mega").size == size) }
            }.drop(5).sorted()
            println("BENCH $size build_us=${build/1000} p50_us=${times[14]/1000} p95_us=${times[28]/1000}")
        }
    }
}
