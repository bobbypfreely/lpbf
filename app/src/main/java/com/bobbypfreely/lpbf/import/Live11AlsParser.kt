package com.bobbypfreely.lpbf.import

object Live11AlsParser {
    fun parse(xmlBytes: ByteArray, defaultChain: Int): AlsParseOutput {
        return Live10AlsParser.parseModern(xmlBytes, defaultChain)
    }
}