package dev.tvsopen.transport

import dev.tvsopen.protocol.ProtocolDriver

/** Display-only synthetic tests. No activation, calibration or vehicle-control changes. */
internal enum class ClusterDisplayTest(val label: String, val repeats: Int = 1) {
    NUMBER("Native caller — number only"),
    NAME("Native caller — name only"),
    COMPLETE("Native caller — name and number"),
    TEXT("Caller text — CALL FROM"),
    MESSAGE("Test SMS — two text rows"),
    MESSAGE_REPEAT("Test SMS — three repeats", 3);

    companion object {
        // Reserved fictional NANP number; never placed as a real call.
        private const val NUMBER_VALUE = "2025550147"
        private const val NAME_VALUE = "TEST NUMBER"

        fun frames(test: ClusterDisplayTest, driver: ProtocolDriver): List<ByteArray> = when (test) {
            NUMBER -> driver.buildCallerFrames(NUMBER_VALUE, "1", null)
            NAME -> driver.buildCallerFrames("", "", NAME_VALUE).filter {
                it.size == 21 && (it[1].toInt() and 0xFF) == 0x43 && (it[2].toInt() and 0xFF) == 2
            }
            COMPLETE -> driver.buildCallerFrames(NUMBER_VALUE, "1", NAME_VALUE)
            TEXT -> listOfNotNull(driver.buildTextRow(0, "CALL FROM"), driver.buildTextRow(1, NAME_VALUE))
            MESSAGE, MESSAGE_REPEAT -> listOfNotNull(driver.buildTextRow(0, "SMS FROM TEST"),
                driver.buildTextRow(1, "HELLO"))
        }

        fun clearFrames(test: ClusterDisplayTest, driver: ProtocolDriver): List<ByteArray> = when (test) {
            NUMBER, NAME, COMPLETE -> driver.buildCallEndedFrames()
            TEXT, MESSAGE, MESSAGE_REPEAT -> listOfNotNull(driver.buildTextRow(0, ""), driver.buildTextRow(1, ""))
        }
    }
}
