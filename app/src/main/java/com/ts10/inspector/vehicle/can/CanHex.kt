package com.ts10.inspector.vehicle.can

private val HEX_DIGITS = "0123456789ABCDEF".toCharArray()

/**
 * Hexadecimal en mayúsculas sin separadores. Se usa por trama (cientos por segundo): String.format
 * por byte costaba un Formatter y varias cadenas temporales en cada llamada.
 */
internal fun ByteArray.toUpperHex(): String {
    val chars = CharArray(size * 2)
    forEachIndexed { index, byte ->
        val value = byte.toInt() and 0xff
        chars[index * 2] = HEX_DIGITS[value ushr 4]
        chars[index * 2 + 1] = HEX_DIGITS[value and 0x0f]
    }
    return String(chars)
}
