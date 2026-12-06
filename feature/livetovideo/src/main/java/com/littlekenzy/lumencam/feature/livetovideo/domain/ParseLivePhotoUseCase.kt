package com.littlekenzy.lumencam.feature.livetovideo.domain

import com.littlekenzy.lumencam.feature.livetovideo.data.ClipAnalyzer
import com.littlekenzy.lumencam.feature.livetovideo.data.LivePhotoParser
import javax.inject.Inject

/**
 * Stage 1 Use Case: Parses incoming Live Photos / Motion Photos / paired HEIC+MOV / short videos
 * and enriches each valid source with cached motion, sharpness, face and colour analysis.
 */
class ParseLivePhotoUseCase @Inject constructor(
    private val parser: LivePhotoParser,
    private val analyzer: ClipAnalyzer,
) {
    suspend operator fun invoke(
        uris: List<String>,
        allowStillFallback: Boolean = false,
        companionVideoByStillUri: Map<String, String> = emptyMap(),
        analyzeClips: Boolean = true,
    ): List<ParseLivePhotoResult> {
        val raw = parser.parseAll(
            uris = uris,
            allowStillFallback = allowStillFallback,
            companionVideoByStillUri = companionVideoByStillUri,
        )
        if (!analyzeClips) return raw
        return raw.map { res ->
            if (res is ParseLivePhotoResult.Success) {
                val analysis = analyzer.analyze(res.source)
                ParseLivePhotoResult.Success(res.source.copy(analysis = analysis))
            } else res
        }
    }
}
