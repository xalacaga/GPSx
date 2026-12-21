// SPDX-License-Identifier: AGPL-3.0-only

package com.gpsx.tv.retro

import java.io.Closeable
import java.util.concurrent.Executor

/** Random reads from a file that stays on the share. */
interface RandomRead : Closeable {
    val size: Long

    /** Reads up to [length] bytes at [position]; returns the count, 0 or less at the end of the file. */
    fun read(position: Long, target: ByteArray, offset: Int, length: Int): Int
}

/** Shared LRU for fixed-size blocks. Network I/O never holds this monitor. */
class DiscCache(private val capacity: Int) {
    init { require(capacity > 0) }
    private val blocks = LinkedHashMap<Pair<ReadAheadFile, Long>, ByteArray>(capacity, 0.75f, true)
    private var pending = false
    private var hits = 0L
    private var misses = 0L

    @Synchronized fun stats() = Triple(hits, misses, blocks.values.sumOf { it.size })

    @Synchronized internal fun get(file: ReadAheadFile, index: Long, demand: Boolean = false): ByteArray? {
        val result = blocks[file to index]
        if (demand) {
            if (result == null) misses++ else hits++
        }
        return result
    }

    @Synchronized internal fun put(file: ReadAheadFile, index: Long, data: ByteArray) {
        blocks[file to index] = data
        if (blocks.size > capacity) blocks.remove(blocks.keys.first())
    }

    @Synchronized internal fun remove(file: ReadAheadFile) {
        blocks.keys.removeAll { it.first === file }
    }

    @Synchronized internal fun reserve(file: ReadAheadFile, index: Long): Boolean {
        if (pending || blocks.containsKey(file to index)) return false
        pending = true
        return true
    }

    @Synchronized internal fun release() { pending = false }
}

/** At most one speculative read per game. A miss retries failed or incomplete prefetches. */
class ReadAheadFile(
    private val source: RandomRead,
    private val prefetch: Executor,
    private val blockSize: Int = 512 * 1024,
    maxBlocks: Int = 16,
    private val cache: DiscCache = DiscCache(maxBlocks),
) : Closeable {
    init { require(blockSize > 0) }
    private val io = Any()
    @Volatile private var closed = false
    val size = source.size

    fun read(position: Long, target: ByteArray, offset: Int, length: Int): Int {
        require(position >= 0 && length >= 0 && offset >= 0 && offset <= target.size - length)
        var done = 0
        while (done < length && position < size - done) {
            if (closed) throw java.io.IOException("Closed disc")
            val at = position + done
            val index = at / blockSize
            val block = cache.get(this, index, demand = true) ?: load(index)
            val inBlock = (at % blockSize).toInt()
            val count = minOf(length - done, block.size - inBlock)
            System.arraycopy(block, inBlock, target, offset + done, count)
            done += count
            if (inBlock + count >= blockSize / 2 && index < (size - 1) / blockSize) ahead(index + 1)
        }
        return done
    }

    private fun ahead(index: Long) {
        if (!cache.reserve(this, index)) return
        try {
            prefetch.execute {
                try {
                    runCatching { load(index) }
                } finally {
                    cache.release()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            cache.release()
        }
    }

    private fun load(index: Long): ByteArray = synchronized(io) {
        if (closed) throw java.io.IOException("Closed disc")
        cache.get(this, index)?.let { return it }
        val start = index * blockSize
        val buffer = ByteArray(minOf(blockSize.toLong(), size - start).toInt())
        var filled = 0
        while (filled < buffer.size) {
            val count = source.read(start + filled, buffer, filled, buffer.size - filled)
            if (count <= 0) throw java.io.EOFException("Incomplete disc block")
            filled += count
        }
        cache.put(this, index, buffer)
        buffer
    }

    override fun close() {
        synchronized(io) {
            if (closed) return
            closed = true
            cache.remove(this)
            source.close()
        }
    }
}
