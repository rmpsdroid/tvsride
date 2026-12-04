package dev.tvsopen.transport

import dev.tvsopen.protocol.ProtocolDriver

/** Display-only synthetic tests. No activation, calibration or vehicle-control changes. */
internal enum class ClusterDisplayTest(val label: String, val repeats: Int = 1, val intervalMs: Int = 1500) {
    NUMBER("Native caller — number only"),
    NAME("Native caller — name only"),
    COMPLETE("Native caller — name and number"),
    TEXT("Caller text — CALL FROM"),
    MESSAGE("Test SMS — two text rows"),
    MESSAGE_REPEAT("Test SMS — three repeats", 3),
    TEXT_WIDTH("Text width — count visible characters"),
    TEXT_PAGES("Text pages — 3 short previews", 3, 3000);

    companion object {
        // Reserved fictional NANP number; never placed as a real call.
        private const val NUMBER_VALUE = "2025550147"
        private const val NAME_VALUE = "TEST NUMBER"

        fun rounds(test: ClusterDisplayTest, driver: ProtocolDriver): List<List<ByteArray>> =
            if (test == TEXT_PAGES) listOf("PLEASE", "COLLECT", "VEHICLE").mapIndexed { index, body ->
                listOfNotNull(driver.buildTextRow(0, "PAGE ${index + 1}/3"), driver.buildTextRow(1, body))
            } else List(test.repeats) { frames(test, driver) }

        fun frames(test: ClusterDisplayTest, driver: ProtocolDriver): List<ByteArray> = when (test) {
            NUMBER -> driver.buildCallerFrames(NUMBER_VALUE, "1", null)
            NAME -> driver.buildCallerFrames("", "", NAME_VALUE).filter {
                it.size == 21 && (it[1].toInt() and 0xFF) == 0x43 && (it[2].toInt() and 0xFF) == 2
            }
            COMPLETE -> driver.buildCallerFrames(NUMBER_VALUE, "1", NAME_VALUE)
            TEXT -> listOfNotNull(driver.buildTextRow(0, "CALL FROM"), driver.buildTextRow(1, NAME_VALUE))
            MESSAGE, MESSAGE_REPEAT -> listOfNotNull(driver.buildTextRow(0, "SMS FROM TEST"),
                driver.buildTextRow(1, "HELLO"))
            TEXT_WIDTH -> listOfNotNull(driver.buildTextRow(0, "12345678901234567"),
                driver.buildTextRow(1, "ABCDEFGHIJKLMNOPQ"))
            TEXT_PAGES -> listOfNotNull(driver.buildTextRow(0, "PAGE 1/3"), driver.buildTextRow(1, "PLEASE"))
        }

        fun clearFrames(test: ClusterDisplayTest, driver: ProtocolDriver): List<ByteArray> = when (test) {
            NUMBER, NAME, COMPLETE -> driver.buildCallEndedFrames()
            TEXT, MESSAGE, MESSAGE_REPEAT, TEXT_WIDTH, TEXT_PAGES -> listOfNotNull(driver.buildTextRow(0, ""), driver.buildTextRow(1, ""))
        }
    }
}
