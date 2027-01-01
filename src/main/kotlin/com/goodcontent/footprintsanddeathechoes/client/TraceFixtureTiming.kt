// SPDX-License-Identifier: AGPL-3.0-or-later
package com.goodcontent.footprintsanddeathechoes.client

/** Wall time around observation and field draw (including uploads), not a GPU timer.
 * Only active in the disposable visual run; skip menus and empty samples. */
internal object TraceFixtureTiming {
    val enabled = java.lang.Boolean.getBoolean("traces.visualValidation") &&
        System.getProperty("traces.visualFixtureRun") != null
    val hidden by lazy { Window("observe-hidden") }
    val visible by lazy { Window("observe-visible") }
    val draw by lazy { Window("field-draw") }

    class Window(private val operation: String) {
        private val times = LongArray(100)
        private var size = 0
        private var fewest = Int.MAX_VALUE
        private var most = 0
        fun record(start: Long, rows: Int) {
            times[size++] = System.nanoTime() - start
            fewest = minOf(fewest, rows)
            most = maxOf(most, rows)
            if (size < times.size) return
            times.sort()
            TracesClientLog.LOGGER.info(
                "TRACES_FIELD_TIMING op={} n=100 minRows={} maxRows={} medianNs={} p95Ns={} maxNs={}",
                operation, fewest, most, times[49], times[94], times.last(),
            )
            size = 0
            fewest = Int.MAX_VALUE
            most = 0
        }
    }
}
