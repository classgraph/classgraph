/*
 * This file is part of ClassGraph.
 *
 * Author: Luke Hutchison
 *
 * Hosted at: https://github.com/classgraph/classgraph
 *
 * --
 *
 * The MIT License (MIT)
 *
 * Copyright (c) 2026 Luke Hutchison
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
 * documentation files (the "Software"), to deal in the Software without restriction, including without
 * limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of
 * the Software, and to permit persons to whom the Software is furnished to do so, subject to the following
 * conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT
 * LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO
 * EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN
 * AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE
 * OR OTHER DEALINGS IN THE SOFTWARE.
 */
package io.github.classgraph.vfs.internal.recycler;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipException;

import org.jspecify.annotations.Nullable;

/**
 * An {@link InputStream} that inflates deflated zip entry data using an {@link Inflater} acquired from a
 * {@link Recycler} and returned when this stream is closed.
 */
public final class RecycledInflaterInputStream extends InputStream {
    /** The stream of deflated bytes. */
    private final InputStream rawInputStream;

    /** The recycler to which the {@link Inflater} is returned on close. */
    private final Recycler<Inflater, RuntimeException> inflaterRecycler;

    /** The acquired {@link Inflater} (configured with {@code nowrap = true} for zip entries). */
    private final Inflater inflater;

    /** True once this stream has been closed. */
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Lock synchronizing read operations and {@link #close()} access to {@link #inflater}. */
    private final Object lock = new Object();

    /**
     * True once the end of {@link #rawInputStream} has been reached and the trailing dummy byte required by
     * {@code nowrap = true} has been supplied to the inflater.
     */
    private boolean suppliedDummyByte;

    /**
     * Staging buffer for reading deflated input bytes from {@link #rawInputStream}, or null before the first read.
     * Must not be used as an inflate output buffer while the inflater still references it as input.
     */
    private byte @Nullable [] buf;

    /** The size that {@link #buf} grows to once its first fill has been inflated. */
    private final int maxBufSize;

    /** Maximum number of inflated bytes this stream may produce, or {@link Long#MAX_VALUE} if unbounded. */
    private final long maxInflatedBytes;

    /** The entry name for exception messages, or null if not associated with a named zip entry. */
    private final @Nullable String entryName;

    /** Total number of inflated bytes delivered so far, guarded by {@link #lock}. */
    private long totalInflatedBytes;

    /** True once the stream attempted to inflate past {@link #maxInflatedBytes}, guarded by {@link #lock}. */
    private boolean limitExceeded;

    /**
     * The smallest size of the first fill of {@link #buf}, which is otherwise as large as the first read asked for.
     * Reading only the first 64 bytes of each 1 MB deflated entry took 7.5 us per entry with this first fill, 10-12
     * us with an 8 kB first fill, and 40 us when the first fill was 64 kB. Since a read of a whole entry asks for
     * at least as many bytes as the buffer can hold, its first fill is the full buffer, and it is not slowed down.
     */
    private static final int MIN_FIRST_FILL = 4096;

    /** Destination buffer for {@link #read()}. */
    private final byte[] singleByteBuf = new byte[1];

    /**
     * The largest size of {@link #buf}. Reading 64 kB of deflated bytes at a time rather than 8 kB inflated 1 MB
     * entries 25-45% faster, from 1 to 8 threads.
     */
    private static final int INFLATE_BUF_SIZE = 65536;

    /**
     * Constructor, for a stream of deflated bytes of unknown length.
     *
     * @param rawInputStream
     *            the stream of deflated bytes
     * @param inflaterRecycler
     *            the recycler from which to acquire and return the {@link Inflater}, created via
     *            {@link #newInflaterRecycler()}
     */
    public RecycledInflaterInputStream(final InputStream rawInputStream,
            final Recycler<Inflater, RuntimeException> inflaterRecycler) {
        this(rawInputStream, Long.MAX_VALUE, inflaterRecycler);
    }

    /**
     * Constructor.
     *
     * @param rawInputStream
     *            the stream of deflated bytes
     * @param deflatedSize
     *            the number of deflated bytes in the stream, which keeps the buffer that they are read into no
     *            larger than them, or a negative value or {@link Long#MAX_VALUE} if not known
     * @param inflaterRecycler
     *            the recycler from which to acquire and return the {@link Inflater}, created via
     *            {@link #newInflaterRecycler()}
     */
    public RecycledInflaterInputStream(final InputStream rawInputStream, final long deflatedSize,
            final Recycler<Inflater, RuntimeException> inflaterRecycler) {
        this(rawInputStream, deflatedSize, Long.MAX_VALUE, /* entryName = */ null, inflaterRecycler);
    }

    /**
     * Constructor.
     *
     * @param rawInputStream
     *            the stream of deflated bytes
     * @param deflatedSize
     *            the number of deflated bytes in the stream, which keeps the buffer that they are read into no
     *            larger than them, or a negative value or {@link Long#MAX_VALUE} if not known
     * @param maxInflatedBytes
     *            the maximum number of inflated bytes that may be read from this stream, or {@link Long#MAX_VALUE}
     *            for no limit
     * @param entryName
     *            the name of the zip entry for error messages, or null if none
     * @param inflaterRecycler
     *            the recycler from which to acquire and return the {@link Inflater}, created via
     *            {@link #newInflaterRecycler()}
     * @throws IllegalArgumentException
     *             if {@code maxInflatedBytes} is not positive
     */
    public RecycledInflaterInputStream(final InputStream rawInputStream, final long deflatedSize,
            final long maxInflatedBytes, final @Nullable String entryName,
            final Recycler<Inflater, RuntimeException> inflaterRecycler) {
        if (maxInflatedBytes <= 0L) {
            throw new IllegalArgumentException("maxInflatedBytes must be positive, but was " + maxInflatedBytes);
        }
        this.rawInputStream = rawInputStream;
        // The buffer needs at least one byte, which is also where the trailing dummy byte goes
        this.maxBufSize = deflatedSize < 0L ? INFLATE_BUF_SIZE
                : (int) Math.max(1, Math.min(deflatedSize, INFLATE_BUF_SIZE));
        this.maxInflatedBytes = maxInflatedBytes;
        this.entryName = entryName;
        this.inflaterRecycler = inflaterRecycler;
        this.inflater = inflaterRecycler.acquire();
    }

    /**
     * Build the {@link IOException} thrown when a deflated stream exceeds its maximum decompression size.
     *
     * @param entryName
     *            the zip entry name, or null if none
     * @param maxInflatedBytes
     *            the configured maximum decompressed size in bytes
     * @return the {@link IOException}
     */
    public static IOException maxEntryDecompressionSizeExceeded(final @Nullable String entryName,
            final long maxInflatedBytes) {
        return new IOException((entryName == null ? "Deflated stream" : "Zip entry " + entryName)
                + " decompresses to more than " + maxInflatedBytes + " bytes (configure via "
                + "VfsSpec#setMaxEntryDecompressionSize(long) or ClassGraph#setMaxEntryDecompressionSize(long))");
    }

    /**
     * Create a {@link Recycler} of {@link Inflater} instances configured with {@code nowrap = true} for zip entry
     * data.
     *
     * @return the new {@link Inflater} recycler.
     */
    public static Recycler<Inflater, RuntimeException> newInflaterRecycler() {
        return new Recycler<>() {
            @Override
            public Inflater newInstance() {
                return new Inflater(/* nowrap = */ true);
            }

            @Override
            protected void resetInstance(final Inflater inflater) {
                inflater.reset();
            }

            @Override
            protected void closeInstance(final Inflater inflater) {
                // (Inflater is AutoCloseable only from JDK 25 onward, so end() is called directly)
                inflater.end();
            }
        };
    }

    /**
     * Check that this stream has not been closed.
     *
     * @throws IOException
     *             if this stream has been closed.
     */
    private void checkNotClosed() throws IOException {
        if (closed.get()) {
            throw new IOException("InputStream is already closed");
        }
    }

    @Override
    public int read() throws IOException {
        synchronized (lock) {
            checkNotClosed();
            if (limitExceeded) {
                throw maxEntryDecompressionSizeExceeded(entryName, maxInflatedBytes);
            }
            if (inflater.finished()) {
                return -1;
            }
            final var numInflatedBytesRead = read(singleByteBuf, 0, 1);
            if (numInflatedBytesRead < 0) {
                return -1;
            } else {
                return singleByteBuf[0] & 0xff;
            }
        }
    }

    @Override
    public int read(final byte[] outBuf, final int off, final int len) throws IOException {
        synchronized (lock) {
            return readInflated(outBuf, off, len);
        }
    }

    /**
     * Inflate up to {@code len} bytes into {@code outBuf}. The caller must hold {@link #lock}.
     *
     * @param outBuf
     *            the destination buffer
     * @param off
     *            the offset in the destination buffer to start writing at
     * @param len
     *            the maximum number of bytes to inflate
     * @return the number of bytes inflated, or -1 at the end of the stream
     * @throws IOException
     *             if this stream has been closed, or the deflated data could not be read or is invalid
     */
    private int readInflated(final byte[] outBuf, final int off, final int len) throws IOException {
        checkNotClosed();
        // Check the destination range before anything is read, as InputStream#read(byte[], int, int) requires.
        // (This also means a negative len throws IndexOutOfBoundsException, and a null outBuf is rejected here, so
        // that the only thing that can throw NullPointerException below is the Inflater.)
        Objects.checkFromIndexSize(off, len, outBuf.length);
        if (len == 0) {
            return 0;
        }
        if (limitExceeded) {
            throw maxEntryDecompressionSizeExceeded(entryName, maxInflatedBytes);
        }
        try {
            // Keep fetching data from rawInputStream until buffer is full or inflater has finished
            var totInflatedBytes = 0;
            while (!inflater.finished() && totInflatedBytes < len) {
                final int numInflatedBytes;
                final boolean probingPastLimit;
                try {
                    if (maxInflatedBytes < Long.MAX_VALUE) {
                        final var remainingBudget = maxInflatedBytes - totalInflatedBytes;
                        if (remainingBudget == 0L) {
                            // Already inflated maxInflatedBytes bytes; probe for one more byte to tell whether
                            // the deflate stream ends at the limit or exceeds it
                            probingPastLimit = true;
                            numInflatedBytes = inflater.inflate(singleByteBuf, 0, 1);
                        } else {
                            probingPastLimit = false;
                            final var maxToInflate = (int) Math.min(len - totInflatedBytes, remainingBudget);
                            numInflatedBytes = inflater.inflate(outBuf, off + totInflatedBytes, maxToInflate);
                        }
                    } else {
                        probingPastLimit = false;
                        numInflatedBytes = inflater.inflate(outBuf, off + totInflatedBytes, len - totInflatedBytes);
                    }
                } catch (NullPointerException | IllegalStateException e) {
                    // Closing the Vfs ends the Inflater, which can happen while this stream is being read. Which
                    // exception an ended Inflater throws depends on the JDK version (JDK 17 throws
                    // NullPointerException, JDK 25 throws IllegalStateException), so both are translated into the
                    // IOException that reading a closed Vfs throws everywhere else
                    throw new IOException("Cannot read a file after the Vfs has been closed", e);
                }
                if (numInflatedBytes == 0) {
                    if (inflater.needsDictionary()) {
                        // Should not happen for jarfiles
                        throw new IOException("Inflater needs preset dictionary");
                    } else if (inflater.needsInput()) {
                        var buf = this.buf;
                        if (buf == null) {
                            buf = new byte[Math.min(maxBufSize, Math.max(MIN_FIRST_FILL, len - totInflatedBytes))];
                        } else if (buf.length < maxBufSize) {
                            buf = new byte[maxBufSize];
                        }
                        this.buf = buf;
                        // Read a chunk of data from the raw InputStream
                        final var numRawBytesRead = rawInputStream.read(buf, 0, buf.length);
                        if (numRawBytesRead == -1) {
                            if (suppliedDummyByte) {
                                // The inflater wants more input, but the dummy byte has already been supplied
                                // and the raw stream is exhausted, so the deflated data was truncated. Without
                                // this check, a fresh dummy byte would be supplied on every iteration and this
                                // loop would spin forever.
                                throw new EOFException("Unexpected end of deflated zip entry data");
                            }
                            suppliedDummyByte = true;
                            // An extra dummy byte is needed at the end of the input stream when using the
                            // "nowrap" Inflater option. See: ZipFile.ZipFileInflaterInputStream.fill()
                            buf[0] = (byte) 0;
                            inflater.setInput(buf, 0, 1);
                        } else {
                            // Hand the chunk of deflated data to the inflater as its next input
                            inflater.setInput(buf, 0, numRawBytesRead);
                        }
                    }
                } else if (probingPastLimit) {
                    limitExceeded = true;
                    throw maxEntryDecompressionSizeExceeded(entryName, maxInflatedBytes);
                } else {
                    totInflatedBytes += numInflatedBytes;
                    if (maxInflatedBytes < Long.MAX_VALUE) {
                        totalInflatedBytes += numInflatedBytes;
                    }
                }
            }
            if (totInflatedBytes == 0) {
                // If no bytes were inflated, return -1 as required by read() API contract
                return -1;
            }
            return totInflatedBytes;

        } catch (final DataFormatException e) {
            // ZipException has no constructor that takes a cause
            final var zipException = new ZipException(
                    e.getMessage() != null ? e.getMessage() : "Invalid deflated zip entry data");
            zipException.initCause(e);
            throw zipException;
        }
    }

    @Override
    public long skip(final long numToSkip) throws IOException {
        synchronized (lock) {
            checkNotClosed();
            if (numToSkip < 0) {
                throw new IllegalArgumentException("numToSkip cannot be negative");
            } else if (numToSkip == 0) {
                return 0;
            }
            if (limitExceeded) {
                throw maxEntryDecompressionSizeExceeded(entryName, maxInflatedBytes);
            }
            if (inflater.finished()) {
                // (InputStream#skip returns 0 at the end of the stream, it does not return -1)
                return 0;
            }
            // (Use a separate destination buffer -- buf is the inflater's input buffer, see above)
            final var skipBuf = new byte[(int) Math.min(numToSkip, INFLATE_BUF_SIZE)];
            var totBytesSkipped = 0L;
            while (totBytesSkipped < numToSkip) {
                final var readLen = (int) Math.min(numToSkip - totBytesSkipped, skipBuf.length);
                final var numBytesRead = readInflated(skipBuf, 0, readLen);
                if (numBytesRead > 0) {
                    totBytesSkipped += numBytesRead;
                } else {
                    break;
                }
            }
            return totBytesSkipped;
        }
    }

    @Override
    public int available() throws IOException {
        synchronized (lock) {
            checkNotClosed();
            // How many inflated bytes can be read without blocking is not known, so return 1 until the end of the
            // entry, and 0 afterwards, as InflaterInputStream does
            return inflater.finished() ? 0 : 1;
        }
    }

    /**
     * Mark is not supported by this stream (no-op).
     */
    @Override
    public synchronized void mark(final int readlimit) {
        // No-op
    }

    @Override
    public synchronized void reset() throws IOException {
        throw new IOException("mark/reset not supported");
    }

    @Override
    public boolean markSupported() {
        return false;
    }

    @Override
    public void close() {
        if (!closed.getAndSet(true)) {
            // The raw stream is closed before the lock is taken. A raw stream that throws once closed, as a
            // SliceInputStream does, then stops a read in progress on another thread at its next read of the raw
            // stream, rather than letting it go on to inflate everything it asked for while this close waits
            try {
                rawInputStream.close();
            } catch (final Exception e) {
                // Ignore
            }
            // Reset and recycle the inflater only once no read is using it. A read that starts after this sees
            // that the stream is closed, and does not touch the inflater
            synchronized (lock) {
                inflaterRecycler.recycle(inflater);
            }
        }
    }
}
