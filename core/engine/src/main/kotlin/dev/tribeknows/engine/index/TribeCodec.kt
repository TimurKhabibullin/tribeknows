package dev.tribeknows.engine.index

import org.apache.lucene.codecs.FilterCodec
import org.apache.lucene.codecs.KnnVectorsFormat
import org.apache.lucene.codecs.KnnVectorsReader
import org.apache.lucene.codecs.KnnVectorsWriter
import org.apache.lucene.codecs.lucene104.Lucene104Codec
import org.apache.lucene.codecs.lucene99.Lucene99HnswVectorsFormat
import org.apache.lucene.index.SegmentReadState
import org.apache.lucene.index.SegmentWriteState

/**
 * Стандартный формат векторов с пределом 4096 измерений вместо 1024 (docs/adr/0002).
 * Имя записывается в сегменты, поэтому класс зарегистрирован в META-INF/services.
 */
class TribeHnswVectorsFormat : KnnVectorsFormat(NAME) {
    private val delegate = Lucene99HnswVectorsFormat()

    override fun fieldsWriter(state: SegmentWriteState): KnnVectorsWriter = delegate.fieldsWriter(state)
    override fun fieldsReader(state: SegmentReadState): KnnVectorsReader = delegate.fieldsReader(state)
    override fun getMaxDimensions(fieldName: String): Int = MAX_DIMENSIONS

    companion object {
        const val NAME = "TribeHnsw"
        const val MAX_DIMENSIONS = 4096
    }
}

class TribeCodec : FilterCodec(NAME, Lucene104Codec()) {
    private val vectors = TribeHnswVectorsFormat()
    override fun knnVectorsFormat(): KnnVectorsFormat = vectors

    companion object {
        const val NAME = "TribeCodec"
    }
}
