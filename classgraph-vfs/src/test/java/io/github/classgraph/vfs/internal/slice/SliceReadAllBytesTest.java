package io.github.classgraph.vfs.internal.slice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Tests the reading of a resource into a byte array. The length of a deflated zip entry is only a hint, since it is
 * read from the zipfile itself, so it can be wrong in either direction, and it can be a lie told by a zipfile that
 * is trying to make the reader allocate more memory than it has.
 */
public class SliceReadAllBytesTest {
    /** An {@link InputStream} that records whether it was closed. */
    private static class ClosedRecordingInputStream extends ByteArrayInputStream {
        /** True once this stream has been closed. */
        boolean closed;

        /**
         * Constructor.
         *
         * @param content
         *            the content of the stream
         */
        ClosedRecordingInputStream(final byte[] content) {
            super(content);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /**
     * Content of the given length, with a different value every few bytes, so that content read in the wrong order
     * or with a byte dropped does not still match.
     *
     * @param length
     *            the length of the content
     * @return the content
     */
    private static byte[] content(final int length) {
        final var content = new byte[length];
        for (var i = 0; i < length; i++) {
            content[i] = (byte) (i * 31);
        }
        return content;
    }

    /**
     * The whole stream is read whether its length is known, unknown, overstated or understated, since the length of
     * a zip entry is only a hint.
     *
     * @throws IOException
     *             if a stream could not be read
     */
    @Test
    public void theWholeStreamIsReadWhateverItsLengthWasSaidToBe() throws IOException {
        // A stream longer than the default buffer size, so that the buffer has to be grown when the length is not
        // known in advance
        final var content = content(100_000);

        for (final long lengthHint : new long[] { -1L, 0L, 1L, content.length / 2, content.length,
                content.length * 2L }) {
            assertThat(Slice.readAllBytesAsArray(new ByteArrayInputStream(content), lengthHint))
                    .as("length hint %d", lengthHint).containsExactly(content);
        }
    }

    /**
     * A stream whose length is not known is read into a 64kb buffer, and a stream that runs on past the length it
     * was said to have is read on in blocks of at least 64kb, rather than into a buffer that doubles from the wrong
     * length a few hundred bytes at a time.
     *
     * @throws IOException
     *             if a stream could not be read
     */
    @Test
    public void aStreamOfUnknownOrUnderstatedLengthIsReadInBlocksOfAtLeast64kb() throws IOException {
        final var content = content(1024 * 1024);
        for (final long lengthHint : new long[] { -1L, 100L }) {
            final List<Integer> readLengths = new ArrayList<>();
            final var inputStream = new ByteArrayInputStream(content) {
                @Override
                public synchronized int read(final byte[] b, final int off, final int len) {
                    readLengths.add(len);
                    return super.read(b, off, len);
                }
            };
            assertThat(Slice.readAllBytesAsArray(inputStream, lengthHint)).containsExactly(content);
            // The first read fills the buffer that the length hint sized. Every read after it has at least 64kb of
            // room, less what the first read filled and the byte read to find out whether the stream had ended.
            assertThat(readLengths.get(0)).as("length hint %d", lengthHint)
                    .isEqualTo(lengthHint < 0 ? 65536 : (int) lengthHint);
            assertThat(readLengths.subList(1, readLengths.size())).as("length hint %d", lengthHint)
                    .allSatisfy(len -> assertThat(len).isGreaterThanOrEqualTo(65536 - 101));
        }
    }

    /**
     * An empty stream is read as an empty array, rather than failing.
     *
     * @throws IOException
     *             if a stream could not be read
     */
    @Test
    public void anEmptyStreamIsReadAsAnEmptyArray() throws IOException {
        assertThat(Slice.readAllBytesAsArray(new ByteArrayInputStream(new byte[0]), -1L)).isEmpty();
        assertThat(Slice.readAllBytesAsArray(new ByteArrayInputStream(new byte[0]), 0L)).isEmpty();
    }

    /**
     * The stream is closed once it has been read, so that reading a resource does not leak the handle it was read
     * through.
     *
     * @throws IOException
     *             if the stream could not be read
     */
    @Test
    public void theStreamIsClosedOnceItHasBeenRead() throws IOException {
        final var inputStream = new ClosedRecordingInputStream(content(16));
        assertThat(Slice.readAllBytesAsArray(inputStream, 16L)).hasSize(16);
        assertThat(inputStream.closed).isTrue();
    }

    /**
     * A stream that returns zero from a read into a buffer with room left in it does not make the buffer grow,
     * since the buffer is not full. If it grew on every such read, a few dozen of them would grow it to
     * {@link Slice#MAX_BUFFER_SIZE} to hold a handful of bytes.
     *
     * @throws IOException
     *             if the stream could not be read
     */
    @Test
    public void aStreamThatReturnsZeroFromAReadDoesNotGrowTheBuffer() throws IOException {
        final var content = content(64);
        final var inputStream = new ByteArrayInputStream(content) {
            /** Whether the next read of a non-empty range returns zero. */
            private boolean returnZero = true;

            @Override
            public synchronized int read(final byte[] b, final int off, final int len) {
                returnZero = !returnZero;
                return len > 0 && !returnZero ? 0 : super.read(b, off, Math.min(len, 1));
            }
        };
        assertThat(Slice.readAllBytesAsArray(inputStream, -1L)).containsExactly(content);
    }

    /**
     * A length that is too large to fit in an array is rejected before anything is read, rather than after
     * inflating up to 2GB of content that cannot be returned. The stream is still closed, since the caller has
     * handed it over: for a deflated zip entry, closing it is what returns its inflater.
     */
    @Test
    public void aLengthThatIsTooLargeToFitInAnArrayIsRejected() {
        final var inputStream = new ClosedRecordingInputStream(content(16));
        assertThatThrownBy(() -> Slice.readAllBytesAsArray(inputStream, Slice.MAX_BUFFER_SIZE + 1L))
                .isInstanceOf(IOException.class).hasMessage("InputStream is too large to read");
        assertThat(inputStream.closed).isTrue();
    }

    /**
     * An overstated length hint larger than 16 MiB does not make {@link Slice#readAllBytesAsArray} jump directly to
     * the hinted size once the 16 MiB initial buffer fills; instead the buffer doubles.
     *
     * @throws IOException
     *             if the stream could not be read.
     */
    @Test
    public void anOverstatedLargeLengthHintGrowsByDoubling() throws IOException {
        final var actualLength = 16 * 1024 * 1024 + 1024;
        final List<Integer> readLengths = new ArrayList<>();
        final var stream = new InputStream() {
            private int remaining = actualLength;

            @Override
            public int read() {
                if (remaining <= 0) {
                    return -1;
                }
                remaining--;
                return 0;
            }

            @Override
            public int read(final byte[] b, final int off, final int len) {
                readLengths.add(len);
                if (remaining <= 0) {
                    return -1;
                }
                final var n = Math.min(len, remaining);
                remaining -= n;
                return n;
            }
        };
        final var result = Slice.readAllBytesAsArray(stream, 512L * 1024 * 1024);
        assertThat(result).hasSize(actualLength);
        // First read fills the 16 MiB initial buffer; after probing 1 byte, the buffer doubles to 32 MiB rather
        // than jumping to 512 MiB
        assertThat(readLengths.get(0)).isEqualTo(16 * 1024 * 1024);
        assertThat(readLengths.get(1)).isEqualTo(16 * 1024 * 1024 - 1);
    }

    /**
     * Reading with an explicit maximum length succeeds at the boundary and throws {@link IOException} when the
     * stream runs past it, closing the stream in both cases.
     *
     * @throws IOException
     *             if reading within the limit fails.
     */
    @Test
    public void maxLengthBoundsReadAllBytesAsArray() throws IOException {
        final var bytes = content(256);
        final var exactStream = new ClosedRecordingInputStream(bytes);
        assertThat(Slice.readAllBytesAsArray(exactStream, -1L, bytes.length)).isEqualTo(bytes);
        assertThat(exactStream.closed).isTrue();

        final var overStream = new ClosedRecordingInputStream(bytes);
        assertThatThrownBy(() -> Slice.readAllBytesAsArray(overStream, -1L, bytes.length - 1))
                .isInstanceOf(IOException.class).hasMessage("InputStream too large to read into array");
        assertThat(overStream.closed).isTrue();
    }
}
