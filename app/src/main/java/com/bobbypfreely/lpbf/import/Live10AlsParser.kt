package com.bobbypfreely.lpbf.import

import org.xmlpull.v1.XmlPullParser

object Live10AlsParser {

    fun parse(xmlBytes: ByteArray, defaultChain: Int): AlsParseOutput {
        return parseModern(xmlBytes, defaultChain)
    }

    internal fun parseModern(xmlBytes: ByteArray, defaultChain: Int): AlsParseOutput {
        val drumRackMappings = mutableListOf<DrumPadMapping>()
        val multiSampleMappings = mutableListOf<DrumPadMapping>()
        var missingNoteCount = 0

        val parser = AbletonAlsImporter.newParser(xmlBytes)
        var depth = 0

        var insideDrumBranch = false
        var drumBranchDepth = 0
        var insideMultiSample = false
        var multiSampleDepth = 0

        var insideZoneSettings = false
        var insideKeyRange = false
        var insideSampleRef = false
        var insideFileRef = false

        var currentReceivingNote: Int? = null
        var currentKeyMin: Int? = null
        var currentRootKey: Int? = null
        var currentRelativePath: String? = null
        var currentAbsolutePath: String? = null
        var currentFileName: String? = null
        var currentPartName: String? = null

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    depth++
                    when (parser.name) {
                        "DrumBranchPreset" -> {
                            insideDrumBranch = true
                            drumBranchDepth = depth
                            currentReceivingNote = null
                            currentRelativePath = null
                            currentAbsolutePath = null
                            currentFileName = null
                            currentPartName = null
                        }
                        "MultiSamplePart" -> {
                            insideMultiSample = true
                            multiSampleDepth = depth
                            currentKeyMin = null
                            currentRootKey = null
                            currentRelativePath = null
                            currentAbsolutePath = null
                            currentFileName = null
                            currentPartName = null
                        }
                        "ZoneSettings" -> if (insideDrumBranch) insideZoneSettings = true
                        "KeyRange" -> if (insideMultiSample) insideKeyRange = true
                        "SampleRef" -> if (insideDrumBranch || insideMultiSample) insideSampleRef = true
                        "FileRef" -> if (insideSampleRef) insideFileRef = true
                        "ReceivingNote" -> if (insideDrumBranch && insideZoneSettings) {
                            parser.getAttributeValue(null, "Value")?.toIntOrNull()?.let {
                                currentReceivingNote = it
                            }
                        }
                        "Min" -> if (insideMultiSample && insideKeyRange && currentKeyMin == null) {
                            parser.getAttributeValue(null, "Value")?.toIntOrNull()?.let {
                                currentKeyMin = it
                            }
                        }
                        "RootKey" -> if (insideMultiSample && currentRootKey == null) {
                            parser.getAttributeValue(null, "Value")?.toIntOrNull()?.let {
                                currentRootKey = it
                            }
                        }
                        "RelativePath" -> if (insideFileRef) {
                            parser.getAttributeValue(null, "Value")?.takeIf { it.isNotBlank() }?.let {
                                currentRelativePath = it
                            }
                        }
                        "Path" -> if (insideFileRef && currentAbsolutePath == null) {
                            parser.getAttributeValue(null, "Value")?.takeIf { it.isNotBlank() }?.let {
                                currentAbsolutePath = it
                            }
                        }
                        "Name" -> {
                            val v = parser.getAttributeValue(null, "Value")
                            if (!v.isNullOrBlank()) {
                                if (insideFileRef && currentFileName == null) {
                                    currentFileName = v
                                } else if ((insideDrumBranch || insideMultiSample) && !insideFileRef && currentPartName == null) {
                                    currentPartName = v
                                }
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "FileRef" -> insideFileRef = false
                        "SampleRef" -> insideSampleRef = false
                        "ZoneSettings" -> insideZoneSettings = false
                        "KeyRange" -> insideKeyRange = false
                        "DrumBranchPreset" -> {
                            if (insideDrumBranch && depth == drumBranchDepth) {
                                val rawPath = currentRelativePath?.takeIf { it.isNotBlank() }
                                    ?: currentAbsolutePath?.takeIf { it.isNotBlank() }
                                    ?: currentFileName?.takeIf { it.isNotBlank() }
                                val rawNote = currentReceivingNote
                                if (rawNote != null && !rawPath.isNullOrBlank()) {
                                    drumRackMappings.add(
                                        DrumPadMapping(
                                            chain = defaultChain,
                                            row = -1,
                                            col = -1,
                                            midiNote = 128 - rawNote,
                                            sampleFileName = AbletonAlsImporter.sanitizeFileName(rawPath),
                                            rawRelativePath = rawPath,
                                            padName = currentPartName,
                                            sourceType = AlsSourceType.DRUM_RACK
                                        )
                                    )
                                } else if (!rawPath.isNullOrBlank()) {
                                    missingNoteCount++
                                }
                                insideDrumBranch = false
                            }
                        }
                        "MultiSamplePart" -> {
                            if (insideMultiSample && depth == multiSampleDepth) {
                                val rawPath = currentRelativePath?.takeIf { it.isNotBlank() }
                                    ?: currentAbsolutePath?.takeIf { it.isNotBlank() }
                                    ?: currentFileName?.takeIf { it.isNotBlank() }
                                    ?: currentPartName?.takeIf { AbletonAlsImporter.audioRegex.matches(it) }
                                val midiNote = currentKeyMin ?: currentRootKey
                                if (!rawPath.isNullOrBlank()) {
                                    multiSampleMappings.add(
                                        DrumPadMapping(
                                            chain = defaultChain,
                                            row = -1,
                                            col = -1,
                                            midiNote = midiNote ?: -1,
                                            sampleFileName = AbletonAlsImporter.sanitizeFileName(rawPath),
                                            rawRelativePath = rawPath,
                                            padName = currentPartName,
                                            sourceType = AlsSourceType.MULTI_SAMPLE_PART
                                        )
                                    )
                                }
                                insideMultiSample = false
                            }
                        }
                    }
                    depth--
                }
            }
            eventType = parser.next()
        }

        return AlsParseOutput(drumRackMappings, multiSampleMappings, missingNoteCount)
    }
}