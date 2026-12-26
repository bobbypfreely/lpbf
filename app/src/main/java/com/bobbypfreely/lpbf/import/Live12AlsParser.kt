package com.bobbypfreely.lpbf.import

object Live12AlsParser {
    fun parse(xmlBytes: ByteArray, defaultChain: Int): AlsParseOutput {
        return Live10AlsParser.parseModern(xmlBytes, defaultChain)
    }
}