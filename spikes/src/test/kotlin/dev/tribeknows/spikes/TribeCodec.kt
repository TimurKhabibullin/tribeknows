package dev.tribeknows.spikes

import org.apache.lucene.codecs.FilterCodec
import org.apache.lucene.codecs.KnnVectorsFormat
import org.apache.lucene.codecs.KnnVectorsReader
import org.apache.lucene.codecs.KnnVectorsWriter
import org.apache.lucene.codecs.lucene104.Lucene104Codec
import org.apache.lucene.codecs.lucene99.Lucene99HnswVectorsFormat
import org.apache.lucene.index.SegmentReadState
import org.apache.lucene.index.SegmentWriteState

/**
 * Формат векторов, который отличается от стандартного только пределом размерности:
 * 4096 вместо 1024. Нужен для облачных эмбеддингов на 1536 и 3072 измерения.
 * Регистрируется через META-INF/services, иначе индекс нельзя будет открыть на чтение.
 */
class TribeHnswVectorsFormat : KnnVectorsFormat("TribeHnsw") {
    private val delegate = Lucene99HnswVectorsFormat()

    override fun fieldsWriter(state: SegmentWriteState): KnnVectorsWriter = delegate.fieldsWriter(state)
    override fun fieldsReader(state: SegmentReadState): KnnVectorsReader = delegate.fieldsReader(state)
    override fun getMaxDimensions(fieldName: String): Int = MAX_DIMENSIONS

    companion object {
        const val MAX_DIMENSIONS = 4096
    }
}

class TribeCodec : FilterCodec("TribeCodec", Lucene104Codec()) {
    private val vectors = TribeHnswVectorsFormat()
    override fun knnVectorsFormat(): KnnVectorsFormat = vectors
}
