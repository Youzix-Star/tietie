package io.github.youzixstar.tietie.qrxfer

/** Tunables shared by the top-right menu and the transfer manager. */
object QrSettings {
    const val DEFAULT_FPS = 20
    const val DEFAULT_FRAME_BYTES = 1465
    val FPS_OPTIONS: List<Int> = listOf(10, 15, 20, 24, 30)
    val FRAME_BYTES_OPTIONS: List<Int> = listOf(500, 1000, 1465, 1850, 2331, 2953)
    const val MAX_FILE_BYTES: Int = OpticalProtocol.MAX_FILE_BYTES
    const val MIN_FRAME_BYTES: Int = OpticalProtocol.HEADER_LEN + 64
}
