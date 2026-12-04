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
package io.github.classgraph.vfs;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteOrder;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

import org.jetbrains.annotations.Unmodifiable;
import org.jspecify.annotations.Nullable;

import io.github.classgraph.vfs.internal.slice.Slice;
import io.github.classgraph.vfs.internal.zip.FastZipEntry;
import io.github.classgraph.vfs.reader.RandomAccessOrSequentialReader;

/** An entry in a zipfile or jarfile. */
final class ArchiveEntry extends VfsEntry {
    /** The underlying zip entry. */
    private final FastZipEntry zipEntry;

    /** The entry path relative to the archive's package root. */
    private final String name;

    /** POSIX file permissions ordered from {@code 0400} down to {@code 0001}. */
    private static final PosixFilePermission[] POSIX_FILE_PERMISSION_BITS = { PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_READ,
            PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_READ,
            PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE };

    /**
     * Constructor.
     *
     * @param root
     *            the archive root containing this entry.
     * @param zipEntry
     *            the zip entry.
     * @param name
     *            the entry path relative to the archive's package root.
     */
    ArchiveEntry(final ArchiveRoot root, final FastZipEntry zipEntry, final String name) {
        super(root);
        this.zipEntry = zipEntry;
        this.name = name;
    }

    // -------------------------------------------------------------------------------------------------------------

    @Override
    public String getPathFromRoot() {
        return name;
    }

    @Override
    public String getRawPathFromRoot() {
        return zipEntry.entryName;
    }

    @Override
    public String getPath() {
        return zipEntry.getPath();
    }

    @Override
    public long getLength() {
        return zipEntry.uncompressedSize;
    }

    @Override
    public long getCompressedSize() {
        // A compressed size that runs past the end of the zipfile is not the number of bytes the entry occupies,
        // and RandomAccessOrSequentialReader decides from this whether to believe the uncompressed size the entry
        // declares, so a corrupt compressed size must not let a few bytes declare megabytes
        return zipEntry.getCompressedSizeWithinZipfile();
    }

    @Override
    public long getLastModifiedMillis() {
        return zipEntry.getLastModifiedMillis();
    }

    @Override
    public @Nullable @Unmodifiable Set<PosixFilePermission> getPosixFilePermissions() {
        final var fileAttributes = zipEntry.fileAttributes;
        if (fileAttributes == 0) {
            // Zip entries written by tools that do not record Unix mode bits have zero file attributes
            return null;
        }
        // An EnumSet iterates in PosixFilePermission declaration order, i.e. owner then group then others, and
        // read then write then execute within each
        final Set<PosixFilePermission> permissions = EnumSet.noneOf(PosixFilePermission.class);
        for (var i = 0; i < POSIX_FILE_PERMISSION_BITS.length; i++) {
            if ((fileAttributes & (0400 >> i)) != 0) {
                permissions.add(POSIX_FILE_PERMISSION_BITS[i]);
            }
        }
        return Collections.unmodifiableSet(permissions);
    }

    // -------------------------------------------------------------------------------------------------------------

    @Override
    InputStream openUnchecked() throws IOException {
        return zipEntry.open();
    }

    @Override
    public CloseableByteBuffer read() throws IOException {
        checkRootNotClosed();
        // The slice of a zip entry is a sub-slice of the zipfile, and owns no resources of its own -- the zipfile
        // is released when the root that owns it is closed. But if the zipfile is memory-mapped, the buffer
        // returned here is a view of that mapping, so the mapping has to be held open until the caller closes the
        // wrapper
        // #939
        final var root = getRoot();
        final var releaseMappingView = zipEntry.getRawSlice().acquireMappingView();
        final CloseableByteBuffer buffer;
        try {
            buffer = new CloseableByteBuffer(zipEntry.read(), releaseMappingView, root);
        } catch (final IOException | RuntimeException | Error e) {
            // The caller never sees the buffer if this throws, so nothing else would release the view
            releaseMappingView.run();
            throw e;
        }
        // From here the wrapper owns the view, so a failure to track it is reported by closing the wrapper rather
        // than by releasing the view directly, which would release it twice
        if (!root.trackOpenHandle(buffer)) {
            buffer.close();
            throw new IOException("Cannot read " + getPath() + " after the root has been closed");
        }
        return buffer;
    }

    @Override
    RandomAccessContent openRandomAccess() throws IOException {
        checkRootNotClosed();
        if (zipEntry.isDeflated) {
            // The content has to be inflated from the beginning to reach any given offset, so it is inflated only
            // as far as the furthest offset that is read, and what has been inflated so far is buffered
            final var maxLength = (int) Math.min(getRoot().getVfs().getVfsSpec().getMaxEntryDecompressionSize(),
                    Slice.MAX_BUFFER_SIZE);
            final var reader = new RandomAccessOrSequentialReader(this, ByteOrder.BIG_ENDIAN, maxLength);
            return new RandomAccessContent(reader, reader::close);
        }
        // The slice of a zip entry owns no resources of its own, but if the zipfile is memory-mapped, the reader
        // reads that mapping, so the mapping has to be held open until the caller has finished with the reader
        // #939
        final var slice = zipEntry.getRawSlice();
        final var releaseMappingView = slice.acquireMappingView();
        try {
            return new RandomAccessContent(slice.randomAccessReader(), releaseMappingView);
        } catch (final IOException | RuntimeException | Error e) {
            // The caller never sees the reader if this throws, so nothing else would release the view
            releaseMappingView.run();
            throw e;
        }
    }

    @Override
    public byte[] load() throws IOException {
        checkRootNotClosed();
        return zipEntry.load();
    }

    /**
     * Throw {@link IOException} if the root or its {@link Vfs} has been closed. The path of a zip entry is built
     * anew by each call, and is only needed for the message, so it is only built when the check fails.
     *
     * @throws IOException
     *             if the root or its {@link Vfs} has been closed.
     */
    private void checkRootNotClosed() throws IOException {
        final var root = getRoot();
        if (root.isClosed()) {
            root.checkNotClosed(getPath());
        }
    }
}
