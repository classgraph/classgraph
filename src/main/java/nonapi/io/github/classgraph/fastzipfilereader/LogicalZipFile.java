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
package nonapi.io.github.classgraph.fastzipfilereader;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import nonapi.io.github.classgraph.fileslice.ArraySlice;
import nonapi.io.github.classgraph.fileslice.Slice;
import nonapi.io.github.classgraph.fileslice.reader.RandomAccessReader;
import nonapi.io.github.classgraph.utils.CollectionUtils;
import nonapi.io.github.classgraph.utils.FileUtils;
import nonapi.io.github.classgraph.utils.LogNode;
import nonapi.io.github.classgraph.utils.StringUtils;
import nonapi.io.github.classgraph.utils.VersionFinder;

/**
 * A logical zipfile, which represents a zipfile contained within a ZipFileSlice of a PhysicalZipFile.
 */
public class LogicalZipFile extends ZipFileSlice {
    /**
     * Bit 11 of an entry's general purpose bit flag ("language encoding flag"), indicating that the entry name is
     * UTF-8 encoded rather than CP437.
     */
    private static final int UTF8_NAME_FLAG_BIT = 1 << 11;

    /** The zipfile entries. */
    public List<FastZipEntry> entries;

    /** If true, this is a multi-release jar. */
    private boolean isMultiReleaseJar;

    /** A set of classpath roots found in the classpath for this zipfile. */
    Set<String> classpathRoots = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /** The value of the "Class-Path" manifest entry, if present in the manifest, else null. */
    public String classPathManifestEntryValue;

    /** The value of the "Bundle-ClassPath" manifest entry, if present in the manifest, else null. */
    public String bundleClassPathManifestEntryValue;

    /** The value of the "Add-Exports" manifest entry, if present in the manifest, else null. */
    public String addExportsManifestEntryValue;

    /** The value of the "Add-Opens" manifest entry, if present in the manifest, else null. */
    public String addOpensManifestEntryValue;

    /** The value of the "Automatic-Module-Name" manifest entry, if present in the manifest, else null. */
    public String automaticModuleNameManifestEntryValue;

    /** If true, this is a JRE jar. */
    public boolean isJREJar;

    /** If true, multi-release versions should not be stripped in resource names. */
    private final boolean enableMultiReleaseVersions;

    // -------------------------------------------------------------------------------------------------------------

    /** {@code "META_INF/"}. */
    static final String META_INF_PATH_PREFIX = "META-INF/";

    /** {@code "META-INF/MANIFEST.MF"}. */
    private static final String MANIFEST_PATH = META_INF_PATH_PREFIX + "MANIFEST.MF";

    /** {@code "META-INF/versions/"}. */
    public static final String MULTI_RELEASE_PATH_PREFIX = META_INF_PATH_PREFIX + "versions/";

    /** The {@code "Implementation-Title"} manifest key. */
    private static final byte[] IMPLEMENTATION_TITLE_KEY = manifestKeyToBytes("Implementation-Title");

    /** The {@code "Specification-Title"} manifest key. */
    private static final byte[] SPECIFICATION_TITLE_KEY = manifestKeyToBytes("Specification-Title");

    /** The {@code "Class-Path"} manifest key. */
    private static final byte[] CLASS_PATH_KEY = manifestKeyToBytes("Class-Path");

    /** The {@code "Bundle-ClassPath"} manifest key. */
    private static final byte[] BUNDLE_CLASSPATH_KEY = manifestKeyToBytes("Bundle-ClassPath");

    /** The {@code "Spring-Boot-Classes"} manifest key. */
    private static final byte[] SPRING_BOOT_CLASSES_KEY = manifestKeyToBytes("Spring-Boot-Classes");

    /** The {@code "Spring-Boot-Lib"} manifest key. */
    private static final byte[] SPRING_BOOT_LIB_KEY = manifestKeyToBytes("Spring-Boot-Lib");

    /** The {@code "Multi-Release"} manifest key. */
    private static final byte[] MULTI_RELEASE_KEY = manifestKeyToBytes("Multi-Release");

    /** The {@code "Add-Exports"} manifest key. */
    private static final byte[] ADD_EXPORTS_KEY = manifestKeyToBytes("Add-Exports");

    /** The {@code "Add-Opens"} manifest key. */
    private static final byte[] ADD_OPENS_KEY = manifestKeyToBytes("Add-Opens");

    /** The {@code "Automatic-Module-Name"} manifest key. */
    private static final byte[] AUTOMATIC_MODULE_NAME_KEY = manifestKeyToBytes("Automatic-Module-Name");

    /** For quickly converting ASCII characters to lower case. */
    private static final byte[] toLowerCase = new byte[256];
    static {
        for (int i = 32; i < 127; i++) {
            toLowerCase[i] = (byte) Character.toLowerCase((char) i);
        }
    }

    // -------------------------------------------------------------------------------------------------------------

    /**
     * Construct a logical zipfile from a slice of a physical zipfile.
     *
     * @param zipFileSlice
     *            the zipfile slice
     * @param nestedJarHandler
     *            the nested jar handler
     * @param log
     *            the log
     * @param enableMultiReleaseVersions
     *            if true, multi-release versions should not be stripped from resource names
     * @throws IOException
     *             If an I/O exception occurs.
     * @throws InterruptedException
     *             if the thread was interrupted.
     */
    LogicalZipFile(final ZipFileSlice zipFileSlice, final NestedJarHandler nestedJarHandler, final LogNode log,
            final boolean enableMultiReleaseVersions) throws IOException, InterruptedException {
        super(zipFileSlice);
        this.enableMultiReleaseVersions = enableMultiReleaseVersions;
        readCentralDirectory(nestedJarHandler, log);
    }

    // -------------------------------------------------------------------------------------------------------------

    /**
     * Extract a value from the manifest, and return the value as a string, along with the index after the
     * terminating newline.
     *
     * @param manifest
     *            the manifest bytes
     * @param startIdx
     *            the start index of the manifest value
     * @return the manifest value and end index
     */
    private static Entry<String, Integer> getManifestValue(final byte[] manifest, final int startIdx) {
        // See if manifest entry is split across multiple lines
        int curr = startIdx;
        final int len = manifest.length;
        while (curr < len && manifest[curr] == (byte) ' ') {
            // Skip initial spaces
            curr++;
        }
        final int firstNonSpaceIdx = curr;
        boolean isMultiLine = false;
        for (; curr < len && !isMultiLine; curr++) {
            final byte b = manifest[curr];
            if (b == (byte) '\r' && curr < len - 1 && manifest[curr + 1] == (byte) '\n') {
                if (curr < len - 2 && manifest[curr + 2] == (byte) ' ') {
                    isMultiLine = true;
                }
                break;
            } else if (b == (byte) '\r' || b == (byte) '\n') {
                if (curr < len - 1 && manifest[curr + 1] == (byte) ' ') {
                    isMultiLine = true;
                }
                break;
            }
        }
        String val;
        if (!isMultiLine) {
            // Fast path for single-line value
            val = new String(manifest, firstNonSpaceIdx, curr - firstNonSpaceIdx, StandardCharsets.UTF_8);
        } else {
            // Skip (newline + space) sequences in multi-line values
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            curr = firstNonSpaceIdx;
            for (; curr < len; curr++) {
                final byte b = manifest[curr];
                boolean isLineEnd;
                if (b == (byte) '\r' && curr < len - 1 && manifest[curr + 1] == (byte) '\n') {
                    // CRLF
                    curr += 2;
                    isLineEnd = true;
                } else if (b == '\r' || b == '\n') {
                    // CR or LF
                    curr += 1;
                    isLineEnd = true;
                } else {
                    buf.write(b);
                    isLineEnd = false;
                }
                if (isLineEnd && curr < len && manifest[curr] != (byte) ' ') {
                    // Value ends if line break is not followed by a space
                    break;
                }
                // If line break was followed by a space, then the curr++ in the for loop header will skip it
            }
            try {
                val = buf.toString("UTF-8");
            } catch (final UnsupportedEncodingException e) {
                // Should not happen
                throw new RuntimeException("UTF-8 encoding is not supported in your JRE", e);
            }
        }
        return new SimpleEntry<>(val.endsWith(" ") ? val.trim() : val, curr);
    }

    /**
     * Manifest key to bytes.
     *
     * @param key
     *            the manifest key
     * @return the manifest key bytes, lowercased.
     */
    private static byte[] manifestKeyToBytes(final String key) {
        final byte[] bytes = new byte[key.length()];
        for (int i = 0; i < key.length(); i++) {
            bytes[i] = (byte) Character.toLowerCase(key.charAt(i));
        }
        return bytes;
    }

    /**
     * Key matches at position.
     *
     * @param manifest
     *            the manifest
     * @param key
     *            the key
     * @param pos
     *            the position to try matching
     * @return true if the key matches at this position
     */
    private static boolean keyMatchesAtPosition(final byte[] manifest, final byte[] key, final int pos) {
        if (pos + key.length + 1 > manifest.length || manifest[pos + key.length] != ':') {
            return false;
        }
        for (int i = 0; i < key.length; i++) {
            // Manifest keys are case insensitive. The manifest byte has to be masked to an unsigned value, since
            // a byte >= 0x80 is negative, and would otherwise index outside the lookup table.
            if (toLowerCase[manifest[i + pos] & 0xff] != key[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Parse the manifest entry of a zipfile.
     *
     * @param manifestZipEntry
     *            the manifest zip entry
     * @param log
     *            the log
     * @throws IOException
     *             If an I/O exception occurs.
     * @throws InterruptedException
     *             If the thread was interrupted.
     */
    private void parseManifest(final FastZipEntry manifestZipEntry, final LogNode log)
            throws IOException, InterruptedException {
        // Load contents of manifest entry as a byte array, capping deflated manifests at the larger of the
        // configured entry decompression limit and 2 MiB so a small custom limit does not prevent opening normal
        // jars while still rejecting oversized manifest zip bombs.
        final Slice manifestSlice = manifestZipEntry.getSlice();
        final byte[] manifest;
        if (manifestSlice.isDeflatedZipEntry) {
            final long configuredLimit = physicalZipFile.nestedJarHandler != null
                    && physicalZipFile.nestedJarHandler.scanSpec != null
                            ? physicalZipFile.nestedJarHandler.scanSpec.maxEntryDecompressionSize
                            : NestedJarHandler.DEFAULT_MAX_ENTRY_DECOMPRESSION_SIZE;
            final long maxManifestSize = Math.max(configuredLimit, 2L * 1024 * 1024);
            try (InputStream manifestInputStream = manifestSlice.open(/* resourceToClose = */ null,
                    maxManifestSize)) {
                manifest = NestedJarHandler.readAllBytesAsArray(manifestInputStream,
                        manifestSlice.inflatedLengthHint, maxManifestSize);
            }
        } else {
            manifest = manifestSlice.load();
        }

        // Find field keys (separated by newlines)
        for (int i = 0; i < manifest.length;) {
            // There cannot be any space after a newline before the manifest key, so key starts immediately
            boolean skip = false;
            if (manifest[i] == (byte) '\n' || manifest[i] == (byte) '\r') {
                // Skip blank lines
                skip = true;

            } else if (keyMatchesAtPosition(manifest, IMPLEMENTATION_TITLE_KEY, i)) {
                final Entry<String, Integer> manifestValueAndEndIdx = getManifestValue(manifest,
                        i + IMPLEMENTATION_TITLE_KEY.length + 1);
                if (manifestValueAndEndIdx.getKey().equalsIgnoreCase("Java Runtime Environment")) {
                    isJREJar = true;
                }
                i = manifestValueAndEndIdx.getValue();

            } else if (keyMatchesAtPosition(manifest, SPECIFICATION_TITLE_KEY, i)) {
                final Entry<String, Integer> manifestValueAndEndIdx = getManifestValue(manifest,
                        i + SPECIFICATION_TITLE_KEY.length + 1);
                if (manifestValueAndEndIdx.getKey().equalsIgnoreCase("Java Platform API Specification")) {
                    isJREJar = true;
                }
                i = manifestValueAndEndIdx.getValue();

            } else if (keyMatchesAtPosition(manifest, CLASS_PATH_KEY, i)) {
                final Entry<String, Integer> manifestValueAndEndIdx = getManifestValue(manifest,
                        i + CLASS_PATH_KEY.length + 1);
                // Add Class-Path manifest entry values to classpath
                classPathManifestEntryValue = manifestValueAndEndIdx.getKey();
                if (log != null) {
                    log.log("Found Class-Path entry in manifest file: " + classPathManifestEntryValue);
                }
                i = manifestValueAndEndIdx.getValue();

            } else if (keyMatchesAtPosition(manifest, BUNDLE_CLASSPATH_KEY, i)) {
                final Entry<String, Integer> manifestValueAndEndIdx = getManifestValue(manifest,
                        i + BUNDLE_CLASSPATH_KEY.length + 1);
                // Add Bundle-ClassPath manifest entry values to classpath
                bundleClassPathManifestEntryValue = manifestValueAndEndIdx.getKey();
                if (log != null) {
                    log.log("Found Bundle-ClassPath entry in manifest file: " + bundleClassPathManifestEntryValue);
                }
                i = manifestValueAndEndIdx.getValue();

            } else if (keyMatchesAtPosition(manifest, SPRING_BOOT_CLASSES_KEY, i)) {
                final Entry<String, Integer> manifestValueAndEndIdx = getManifestValue(manifest,
                        i + SPRING_BOOT_CLASSES_KEY.length + 1);
                final String springBootClassesFieldVal = manifestValueAndEndIdx.getKey();
                if (!springBootClassesFieldVal.equals("BOOT-INF/classes")
                        && !springBootClassesFieldVal.equals("BOOT-INF/classes/")
                        && !springBootClassesFieldVal.equals("WEB-INF/classes")
                        && !springBootClassesFieldVal.equals("WEB-INF/classes/")) {
                    throw new IOException("Spring boot classes are at \"" + springBootClassesFieldVal
                            + "\" rather than the standard location \"BOOT-INF/classes/\" or \"WEB-INF/classes/\" "
                            + "-- please report this at https://github.com/classgraph/classgraph/issues");
                }
                i = manifestValueAndEndIdx.getValue();

            } else if (keyMatchesAtPosition(manifest, SPRING_BOOT_LIB_KEY, i)) {
                final Entry<String, Integer> manifestValueAndEndIdx = getManifestValue(manifest,
                        i + SPRING_BOOT_LIB_KEY.length + 1);
                final String springBootLibFieldVal = manifestValueAndEndIdx.getKey();
                if (!springBootLibFieldVal.equals("BOOT-INF/lib") && !springBootLibFieldVal.equals("BOOT-INF/lib/")
                        && !springBootLibFieldVal.equals("WEB-INF/lib")
                        && !springBootLibFieldVal.equals("WEB-INF/lib/")) {
                    throw new IOException("Spring boot lib jars are at \"" + springBootLibFieldVal
                            + "\" rather than the standard location \"BOOT-INF/lib/\" or \"WEB-INF/lib/\" "
                            + "-- please report this at https://github.com/classgraph/classgraph/issues");
                }
                i = manifestValueAndEndIdx.getValue();

            } else if (keyMatchesAtPosition(manifest, MULTI_RELEASE_KEY, i)) {
                final Entry<String, Integer> manifestValueAndEndIdx = getManifestValue(manifest,
                        i + MULTI_RELEASE_KEY.length + 1);
                if (manifestValueAndEndIdx.getKey().equalsIgnoreCase("true")) {
                    isMultiReleaseJar = true;
                }
                i = manifestValueAndEndIdx.getValue();

            } else if (keyMatchesAtPosition(manifest, ADD_EXPORTS_KEY, i)) {
                final Entry<String, Integer> manifestValueAndEndIdx = getManifestValue(manifest,
                        i + ADD_EXPORTS_KEY.length + 1);
                addExportsManifestEntryValue = manifestValueAndEndIdx.getKey();
                if (log != null) {
                    log.log("Found Add-Exports entry in manifest file: " + addExportsManifestEntryValue);
                }
                i = manifestValueAndEndIdx.getValue();

            } else if (keyMatchesAtPosition(manifest, ADD_OPENS_KEY, i)) {
                final Entry<String, Integer> manifestValueAndEndIdx = getManifestValue(manifest,
                        i + ADD_OPENS_KEY.length + 1);
                addOpensManifestEntryValue = manifestValueAndEndIdx.getKey();
                if (log != null) {
                    log.log("Found Add-Opens entry in manifest file: " + addOpensManifestEntryValue);
                }
                i = manifestValueAndEndIdx.getValue();

            } else if (keyMatchesAtPosition(manifest, AUTOMATIC_MODULE_NAME_KEY, i)) {
                final Entry<String, Integer> manifestValueAndEndIdx = getManifestValue(manifest,
                        i + AUTOMATIC_MODULE_NAME_KEY.length + 1);
                automaticModuleNameManifestEntryValue = manifestValueAndEndIdx.getKey();
                if (log != null) {
                    log.log("Found Automatic-Module-Name entry in manifest file: "
                            + automaticModuleNameManifestEntryValue);
                }
                i = manifestValueAndEndIdx.getValue();

            } else {

                // Key name was unrecognized -- skip to next key
                skip = true;
            }

            if (skip) {
                // Field key didn't match -- skip to next key (after next newline that is not followed by a space)
                for (; i < manifest.length - 2; i++) {
                    if (manifest[i] == (byte) '\r' && manifest[i + 1] == (byte) '\n'
                            && manifest[i + 2] != (byte) ' ') {
                        i += 2;
                        break;
                    } else if ((manifest[i] == (byte) '\r' || manifest[i] == (byte) '\n')
                            && manifest[i + 1] != (byte) ' ') {
                        i++;
                        break;
                    }
                }
                if (i >= manifest.length - 2) {
                    break;
                }
            }
        }
    }

    // -------------------------------------------------------------------------------------------------------------

    /**
     * Read the central directory of the zipfile.
     * 
     * @param nestedJarHandler
     *            the nested jar handler
     * @param log
     *            the log
     * @throws IOException
     *             If an I/O exception occurs.
     * @throws InterruptedException
     *             if the thread was interrupted.
     */
    @SuppressWarnings("resource")
    private void readCentralDirectory(final NestedJarHandler nestedJarHandler, final LogNode log)
            throws IOException, InterruptedException {
        if (slice.sliceLength < 22) {
            throw new IOException("Zipfile too short to have a central directory");
        }

        final RandomAccessReader reader = slice.randomAccessReader();

        // The zipfile comment is arbitrary bytes, and the entry data before it is arbitrary bytes too, so a
        // position that merely holds the EOCD signature is not necessarily the EOCD record. The real record is the
        // one whose 22-byte header plus its declared comment length reaches exactly the end of the slice, so
        // require that, and only fall back to the last signature in the slice if no record satisfies it
        long fallbackEocdPos = -1L;

        // Scan for End Of Central Directory (EOCD) signature. Final comment can be up to 64kB in length,
        // so need to scan back that far to determine if this is a valid zipfile. However for speed,
        // initially just try reading back a maximum of 32 characters.
        long eocdPos = -1;
        for (long i = slice.sliceLength - 22, iMin = slice.sliceLength - 22 - 32; i >= iMin && i >= 0L; --i) {
            if (reader.readUnsignedInt(i) == 0x06054b50L) {
                if (i + 22 + reader.readUnsignedShort(i + 20) == slice.sliceLength) {
                    eocdPos = i;
                    break;
                }
                if (fallbackEocdPos < 0L) {
                    fallbackEocdPos = i;
                }
            }
        }
        if (eocdPos < 0 && slice.sliceLength > 22 + 32) {
            // If EOCD signature was not found, read the last 64kB of file to RAM in a single chunk
            // so that we can scan back through it at higher speed to locate the EOCD signature.
            // (The comment can be up to 65535 bytes long, and the EOCD record itself is 22 bytes
            // long, so the record can start as far back as 65557 bytes from the end of the zipfile.)
            final int bytesToRead = (int) Math.min(slice.sliceLength, 22 + 65535);
            final byte[] eocdBytes = new byte[bytesToRead];
            final long readStartOff = slice.sliceLength - bytesToRead;
            if (reader.read(readStartOff, eocdBytes, 0, bytesToRead) < bytesToRead) {
                // Should not happen
                throw new IOException("Zipfile is truncated");
            }
            try (final ArraySlice arraySlice = new ArraySlice(eocdBytes, /* isDeflatedZipEntry = */ false,
                    /* inflatedLengthHint = */ 0L, nestedJarHandler)) {
                final RandomAccessReader eocdReader = arraySlice.randomAccessReader();
                for (long i = eocdBytes.length - 22L; i >= 0L; --i) {
                    if (eocdReader.readUnsignedInt(i) == 0x06054b50L) {
                        final long candidateEocdPos = i + readStartOff;
                        if (candidateEocdPos + 22 + eocdReader.readUnsignedShort(i + 20) == slice.sliceLength) {
                            eocdPos = candidateEocdPos;
                            break;
                        }
                        if (fallbackEocdPos < 0L) {
                            fallbackEocdPos = candidateEocdPos;
                        }
                    }
                }
            }
        }
        if (eocdPos < 0) {
            // No record's comment length reached the end of the slice. Zipfiles do exist with data appended after
            // the comment (a self-extracting archive, say), or with the wrong comment length recorded, and those
            // still have to be readable, so fall back to the last EOCD signature in the slice
            eocdPos = fallbackEocdPos;
        }
        if (eocdPos < 0) {
            throw new IOException("Jarfile central directory signature not found: " + getPath());
        }
        long numEnt = reader.readUnsignedShort(eocdPos + 8);
        if (reader.readUnsignedShort(eocdPos + 4) > 0 || reader.readUnsignedShort(eocdPos + 6) > 0
                || numEnt != reader.readUnsignedShort(eocdPos + 10)) {
            throw new IOException("Multi-disk jarfiles not supported: " + getPath());
        }
        long cenSize = reader.readUnsignedInt(eocdPos + 12);
        long cenOff = reader.readUnsignedInt(eocdPos + 16);
        long cenPos = eocdPos - cenSize;

        // Check for Zip64 End Of Central Directory Locator record
        final long zip64cdLocIdx = eocdPos - 20;
        if (zip64cdLocIdx >= 0 && reader.readUnsignedInt(zip64cdLocIdx) == 0x07064b50L) {
            if (reader.readUnsignedInt(zip64cdLocIdx + 4) > 0 || reader.readUnsignedInt(zip64cdLocIdx + 16) > 1) {
                throw new IOException("Multi-disk jarfiles not supported: " + getPath());
            }
            final long eocdPos64 = reader.readLong(zip64cdLocIdx + 8);
            if (reader.readUnsignedInt(eocdPos64) != 0x06064b50L) {
                throw new IOException("Zip64 central directory at location " + eocdPos64
                        + " does not have Zip64 central directory header: " + getPath());
            }
            final long numEnt64 = reader.readLong(eocdPos64 + 24);
            if (reader.readUnsignedInt(eocdPos64 + 16) > 0 || reader.readUnsignedInt(eocdPos64 + 20) > 0
                    || numEnt64 != reader.readLong(eocdPos64 + 32)) {
                throw new IOException("Multi-disk jarfiles not supported: " + getPath());
            }
            if (numEnt == 0xffff) {
                numEnt = numEnt64;
            } else if (numEnt != numEnt64) {
                // Entry size mismatch -- trigger manual counting of entries
                numEnt = -1L;
            }

            final long cenSize64 = reader.readLong(eocdPos64 + 40);
            if (cenSize == 0xffffffffL) {
                cenSize = cenSize64;
            } else if (cenSize != cenSize64) {
                throw new IOException(
                        "Mismatch in central directory size: " + cenSize + " vs. " + cenSize64 + ": " + getPath());
            }

            // Recalculate the central directory position
            cenPos = eocdPos64 - cenSize;

            final long cenOff64 = reader.readLong(eocdPos64 + 48);
            if (cenOff == 0xffffffffL) {
                cenOff = cenOff64;
            } else if (cenOff != cenOff64) {
                throw new IOException(
                        "Mismatch in central directory offset: " + cenOff + " vs. " + cenOff64 + ": " + getPath());
            }
        }

        if (cenSize > eocdPos) {
            throw new IOException(
                    "Central directory size out of range: " + cenSize + " vs. " + eocdPos + ": " + getPath());
        }

        // Get offset of first local file header
        final long locPos = cenPos - cenOff;
        if (locPos < 0) {
            throw new IOException("Local file header offset out of range: " + locPos + ": " + getPath());
        }

        // Read entries into a byte array, if central directory is smaller than 2GB. If central directory
        // is larger than 2GB, need to read each entry field directly from the zipfile, through a
        // RandomAccessReader over a slice of this zipfile's slice.
        RandomAccessReader cenReader;
        if (cenSize > FileUtils.MAX_BUFFER_SIZE) {
            // Create a slice that covers the central directory (this allows a central directory larger than
            // 2GB to be accessed using the slower FileSlice API, which reads the file directly, but also
            // the slice can be accessed without adding cenPos to each read offset, so that this slice or
            // the slice in the "else" clause below are accessed with the same index, which is the offset
            // from the start of the central directory).
            cenReader = slice.slice(cenPos, cenSize, /* isDeflatedZipEntry = */ false, /* inflatedSizeHint = */ 0L)
                    .randomAccessReader();
        } else {
            // Read the central directory into RAM for speed, then wrap it in an ArraySlice
            // (random access is faster for ArraySlice than for FileSlice)
            final byte[] entryBytes = new byte[(int) cenSize];
            if (reader.read(cenPos, entryBytes, 0, (int) cenSize) < cenSize) {
                // Should not happen
                throw new IOException("Zipfile is truncated");
            }
            cenReader = new ArraySlice(entryBytes, /* isDeflatedZipEntry = */ false, /* inflatedSizeHint = */ 0L,
                    nestedJarHandler).randomAccessReader();
        }

        if (numEnt == -1L) {
            // numEnt and numEnt64 were inconsistent -- manually count entries
            numEnt = 0;
            for (long entOff = 0; entOff + 46 <= cenSize;) {
                final long sig = cenReader.readUnsignedInt(entOff);
                if (sig != 0x02014b50L) {
                    throw new IOException(
                            "Invalid central directory signature: 0x" + Long.toHexString(sig) + ": " + getPath());
                }
                final int filenameLen = cenReader.readUnsignedShort(entOff + 28);
                final int extraFieldLen = cenReader.readUnsignedShort(entOff + 30);
                final int commentLen = cenReader.readUnsignedShort(entOff + 32);
                entOff += 46 + filenameLen + extraFieldLen + commentLen;
                numEnt++;
            }
        }

        //  Can't have more than (Integer.MAX_VALUE - 8) entries, since they are stored in an ArrayList
        if (numEnt > FileUtils.MAX_BUFFER_SIZE) {
            // One alternative in this (impossibly rare) situation would be to return only the first 2B entries
            throw new IOException("Too many zipfile entries: " + numEnt);
        }

        // Make sure there's no DoS attack vector by using a fake number of entries
        if (numEnt > cenSize / 46) {
            // The smallest directory entry is 46 bytes in size
            throw new IOException("Too many zipfile entries: " + numEnt + " (expected a max of " + cenSize / 46
                    + " based on central directory size)");
        }

        // Enumerate entries
        entries = new ArrayList<>((int) numEnt);
        FastZipEntry manifestZipEntry = null;
        FastZipEntry caseFoldedManifestZipEntry = null;
        try {
            int entSize = 0;
            for (long entOff = 0; entOff + 46 <= cenSize; entOff += entSize) {
                final long sig = cenReader.readUnsignedInt(entOff);
                if (sig != 0x02014b50L) {
                    throw new IOException(
                            "Invalid central directory signature: 0x" + Long.toHexString(sig) + ": " + getPath());
                }
                final int filenameLen = cenReader.readUnsignedShort(entOff + 28);
                final int extraFieldLen = cenReader.readUnsignedShort(entOff + 30);
                final int commentLen = cenReader.readUnsignedShort(entOff + 32);
                entSize = 46 + filenameLen + extraFieldLen + commentLen;

                // Get and sanitize entry name
                final long filenameStartOff = entOff + 46;
                final long filenameEndOff = filenameStartOff + filenameLen;
                // The filename has to be within the central directory, otherwise reading it would read beyond the
                // end of it. The record after this one starts past the end of the central directory too, so this
                // entry and every entry after it is dropped.
                if (filenameEndOff > cenSize) {
                    if (log != null) {
                        log.log("Filename extends past the end of the central directory -- dropping the entry at "
                                + "offset " + entOff + " and any entry after it");
                    }
                    break;
                }

                // The extra field area has to be within the central directory too, for the same reason. (The
                // comment is not tested here, because it is never read -- an entry whose comment is the only part
                // of it that does not fit is still readable.)
                if (filenameEndOff + extraFieldLen > cenSize) {
                    if (log != null) {
                        log.log("Extra field area extends past the end of the central directory -- dropping the "
                                + "entry at offset " + entOff + " and any entry after it");
                    }
                    break;
                }
                // Read the entry flag bits before the entry name, since bit 11 gives the name's character encoding
                final int flags = cenReader.readUnsignedShort(entOff + 8);

                final String entryName = ZipEntryNameCodec.readEntryName(cenReader, filenameStartOff, filenameLen,
                        /* isUtf8 = */ (flags & UTF8_NAME_FLAG_BIT) != 0);
                // A '!' in an entry name is an ordinary character, since nested jarfiles are reached by their
                // entries, not by a separator in an entry name, so the filesystem is not consulted
                String entryNameSanitized = FileUtils.sanitizeRelativePath(entryName,
                        /* removeFinalSlash = */ false);
                if (entryNameSanitized.isEmpty() || entryName.endsWith("/")) {
                    // Skip directory entries
                    continue;
                }

                if ((flags & 1) != 0) {
                    if (log != null) {
                        log.log("Skipping encrypted zip entry: " + entryNameSanitized);
                    }
                    continue;
                }

                // Check compression method
                final int compressionMethod = cenReader.readUnsignedShort(entOff + 10);
                if (compressionMethod != /* stored */ 0 && compressionMethod != /* deflated */ 8) {
                    if (log != null) {
                        log.log("Skipping zip entry with invalid compression method " + compressionMethod + ": "
                                + entryNameSanitized);
                    }
                    continue;
                }
                final boolean isDeflated = compressionMethod == /* deflated */ 8;

                // Get compressed and uncompressed size
                long compressedSize = (cenReader.readUnsignedInt(entOff + 20));
                long uncompressedSize = (cenReader.readUnsignedInt(entOff + 24));

                // Get the high 16 bits of the 4-byte external file attributes field, which starts at offset
                // 38. Those are the Unix mode of the entry, if the zipfile was written on a Unix-like system; the
                // low 16 bits hold the MS-DOS attributes, which are of no use here
                final int fileAttributes = cenReader.readUnsignedShort(entOff + 40);

                long pos = cenReader.readUnsignedInt(entOff + 42);

                // Check for Zip64 header in extra fields
                // See:
                // https://pkware.cachefly.net/webdocs/casestudies/APPNOTE.TXT
                // https://github.com/LuaDist/zip/blob/master/proginfo/extrafld.txt
                long lastModifiedMillis = 0L;
                // Set if the Info-ZIP Unicode path extra field renames the entry to a directory, or to nothing
                boolean renamedToDirectoryEntry = false;
                if (extraFieldLen > 0) {
                    for (int extraFieldOff = 0; extraFieldOff + 4 <= extraFieldLen;) {
                        final long tagOff = filenameEndOff + extraFieldOff;
                        final int tag = cenReader.readUnsignedShort(tagOff);
                        final int size = cenReader.readUnsignedShort(tagOff + 2);
                        if (extraFieldOff + 4 + size > extraFieldLen) {
                            // An extra field that extends past the end of the extra field area cannot be read,
                            // and neither can any extra field after it, since its size is what says where the
                            // next one starts. The entry itself is still readable, using the values in its
                            // central directory record.
                            if (log != null) {
                                log.log("Ignoring the rest of the extra fields of zip entry, which has an extra "
                                        + "field that extends past the end of its extra field area: "
                                        + entryNameSanitized);
                            }
                            break;
                        }
                        if (tag == 1) {
                            // Zip64 extended information extra field. Each of the uncompressed size, the
                            // compressed size and the local file header offset is present in this field only
                            // if the central directory field it belongs to holds the overflow marker
                            // 0xffffffff, and the values that are present appear in this fixed order, so which
                            // value each 8 bytes of this field holds depends on which of the central directory
                            // fields overflowed. (The three values can be followed by the 4-byte number of the
                            // disk the entry starts on, which is of no use here, since multi-disk zipfiles are
                            // not supported.)
                            long valueOff = tagOff + 4;
                            final long dataEndOff = valueOff + size;
                            if (uncompressedSize == 0xffffffffL) {
                                if (valueOff + 8 > dataEndOff) {
                                    throw new IOException("Zip64 extra field is missing the uncompressed size: "
                                            + entryNameSanitized);
                                }
                                uncompressedSize = cenReader.readLong(valueOff);
                                valueOff += 8;
                            }
                            if (compressedSize == 0xffffffffL) {
                                if (valueOff + 8 > dataEndOff) {
                                    throw new IOException("Zip64 extra field is missing the compressed size: "
                                            + entryNameSanitized);
                                }
                                compressedSize = cenReader.readLong(valueOff);
                                valueOff += 8;
                            }
                            if (pos == 0xffffffffL) {
                                if (valueOff + 8 > dataEndOff) {
                                    throw new IOException(
                                            "Zip64 extra field is missing the local file header offset: "
                                                    + entryNameSanitized);
                                }
                                pos = cenReader.readLong(valueOff);
                            }

                        } else if (tag == 0x5455 && size >= 1 + 4) {
                            // Extended timestamp: a flags byte, then the last modified time as a signed 32-bit
                            // Unix time in seconds, which is only present if bit 0 of the flags is set. (In a
                            // local file header this can be followed by the access time and the creation time,
                            // but in a central directory entry the last modified time is the only time present,
                            // whatever the other flag bits say.)
                            final int timestampFlags = cenReader.readUnsignedByte(tagOff + 4 + 0);
                            if ((timestampFlags & 1) != 0) {
                                lastModifiedMillis = cenReader.readInt(tagOff + 4 + 1) * 1000L;
                            }

                        } else if (tag == 0x5855 && size >= 4 + 4) {
                            // Unix extra field (deprecated): the last access time, then the last modified time,
                            // both as signed 32-bit Unix times in seconds.
                            // There are also optional UID and GID fields in this extra field (currently ignored)
                            lastModifiedMillis = cenReader.readInt(tagOff + 4 + 4) * 1000L;

                        } else if (tag == 0x7855) {
                            // Info-ZIP Unix UID and GID fields (currently ignored)

                        } else if (tag == 0x7075 && size >= 1) {
                            // Info-ZIP Unicode path extra field. (The size test is what stops the version byte
                            // from being read out of the next extra field, or out of the next central directory
                            // record, when this extra field has an empty data area.)
                            final int version = cenReader.readUnsignedByte(tagOff + 4 + 0);
                            if (version != 1) {
                                // Only version 1 is defined. The entry is still readable under the name in its
                                // central directory record, which is the only name java.util.zip.ZipFile reads,
                                // so keep that name rather than rejecting the whole zipfile
                                if (log != null) {
                                    log.log("Ignoring the Unicode entry name of zip entry, since its Unicode path "
                                            + "extra field is of unknown version " + version + ": "
                                            + entryNameSanitized);
                                }
                            } else if (size > 5) {
                                // Replace non-Unicode entry name with Unicode version. The data area of this
                                // extra field is version(1) + nameCRC32(4) + name, so the name starts 5 bytes
                                // into the data area (i.e. 9 bytes after the tag), and is (size - 5) bytes long.
                                // This extra field's name is always UTF-8, whatever the entry's language
                                // encoding flag says
                                final String unicodeEntryName = ZipEntryNameCodec.readEntryName(cenReader,
                                        tagOff + 9, size - 5, /* isUtf8 = */ true);
                                // The replacement name has to be sanitized, and tested for naming a directory,
                                // exactly as the name it replaces was -- otherwise an entry can carry a path
                                // such as "pkg/../../x" or "/abs/x" simply by declaring it here
                                entryNameSanitized = FileUtils.sanitizeRelativePath(unicodeEntryName,
                                        /* removeFinalSlash = */ false);
                                renamedToDirectoryEntry = entryNameSanitized.isEmpty()
                                        || unicodeEntryName.endsWith("/");
                            }
                        }
                        extraFieldOff += 4 + size;
                    }
                }
                if (renamedToDirectoryEntry) {
                    // Skip directory entries, as above -- the Unicode path extra field can rename an entry into one
                    continue;
                }

                int lastModifiedTimeMSDOS = 0;
                int lastModifiedDateMSDOS = 0;
                if (lastModifiedMillis == 0L) {
                    // If Unix timestamp was not provided, convert zip entry timestamp from MS-DOS format
                    lastModifiedTimeMSDOS = cenReader.readUnsignedShort(entOff + 12);
                    lastModifiedDateMSDOS = cenReader.readUnsignedShort(entOff + 14);
                }

                if (compressedSize < 0) {
                    if (log != null) {
                        log.log("Skipping zip entry with invalid compressed size (" + compressedSize + "): "
                                + entryNameSanitized);
                    }
                    continue;
                }
                if (uncompressedSize < 0) {
                    if (log != null) {
                        log.log("Skipping zip entry with invalid uncompressed size (" + uncompressedSize + "): "
                                + entryNameSanitized);
                    }
                    continue;
                }
                if (pos < 0) {
                    if (log != null) {
                        log.log("Skipping zip entry with invalid pos (" + pos + "): " + entryNameSanitized);
                    }
                    continue;
                }

                final long locHeaderPos = locPos + pos;
                if (locHeaderPos < 0) {
                    if (log != null) {
                        log.log("Skipping zip entry with invalid loc header position (" + locHeaderPos + "): "
                                + entryNameSanitized);
                    }
                    continue;
                }
                if (locHeaderPos + 4 >= slice.sliceLength) {
                    if (log != null) {
                        log.log("Unexpected EOF when trying to read LOC header: " + entryNameSanitized);
                    }
                    continue;
                }

                // Add zip entry
                final FastZipEntry entry = new FastZipEntry(this, locHeaderPos, entryNameSanitized, isDeflated,
                        compressedSize, uncompressedSize, lastModifiedMillis, lastModifiedTimeMSDOS,
                        lastModifiedDateMSDOS, fileAttributes, enableMultiReleaseVersions);
                entries.add(entry);

                // Record manifest entry. A zipfile written by a tool that lower-cased its entry names still has a
                // manifest, and java.util.zip.ZipFile finds that one too (it matches both "META-INF/" and
                // "MANIFEST.MF" a character at a time with the case bit masked off), so an entry whose name differs
                // from the canonical name only in case is recorded as a fallback, rather than the zipfile being
                // read as having no manifest at all
                if (entry.entryName.equals(MANIFEST_PATH)) {
                    manifestZipEntry = entry;
                } else if (entry.entryName.equalsIgnoreCase(MANIFEST_PATH)) {
                    caseFoldedManifestZipEntry = entry;
                }
            }
        } catch (EOFException | IndexOutOfBoundsException e) {
            // Stop reading entries if any entry is not within file
            if (log != null) {
                log.log("Reached premature EOF"
                        + (entries.isEmpty() ? "" : " after reading zip entry " + entries.get(entries.size() - 1)));
            }
        }

        // Of two or more entries with the same name, keep only the last one, since that is the one that JarFile,
        // and so a classloader, finds. The entry that is kept stays at its own position in the central directory.
        final Set<String> namesSeen = new HashSet<>(entries.size() * 2);
        final List<FastZipEntry> lastOfEachName = new ArrayList<>(entries.size());
        for (int i = entries.size() - 1; i >= 0; i--) {
            final FastZipEntry entry = entries.get(i);
            if (namesSeen.add(entry.entryName)) {
                lastOfEachName.add(entry);
            } else if (log != null) {
                log.log("Ignoring an earlier entry with the same name as a later one: " + entry.entryName);
            }
        }
        if (lastOfEachName.size() < entries.size()) {
            Collections.reverse(lastOfEachName);
            entries = lastOfEachName;
        }

        // Parse manifest file, if present. The manifest is looked for under its canonical name first, since that is
        // the name it is stored under in all but a handful of zipfiles, and only then under a differently-cased name
        final FastZipEntry manifestEntry = manifestZipEntry != null ? manifestZipEntry : caseFoldedManifestZipEntry;
        if (manifestEntry != null) {
            parseManifest(manifestEntry, log);
        }

        // For multi-release jars, drop any older or non-versioned entries that are masked by the most recent
        // version-specific entry
        if (isMultiReleaseJar) {
            if (VersionFinder.JAVA_MAJOR_VERSION < 9) {
                if (log != null) {
                    log.log("This is a multi-release jar, but JRE version " + VersionFinder.JAVA_MAJOR_VERSION
                            + " does not support multi-release jars");
                }
            } else {
                if (log != null) {
                    // Find all the unique multirelease versions within the jar
                    final Set<Integer> versionsFound = new HashSet<>();
                    for (final FastZipEntry entry : entries) {
                        if (entry.version > 8) {
                            versionsFound.add(entry.version);
                        }
                    }
                    final List<Integer> versionsFoundSorted = new ArrayList<>(versionsFound);
                    CollectionUtils.sortIfNotEmpty(versionsFoundSorted);
                    log.log("This is a multi-release jar, with versions: "
                            + StringUtils.join(", ", versionsFoundSorted));
                }

                // Sort in decreasing order of version in preparation for version masking
                CollectionUtils.sortIfNotEmpty(entries);

                // Mask files that appear in multiple version sections, so that there is only one entry
                // for each unversioned path, i.e. the versioned path with the highest version number
                final List<FastZipEntry> unversionedZipEntriesMasked = new ArrayList<>(entries.size());
                final Map<String, String> unversionedPathToVersionedPath = new HashMap<>();
                for (final FastZipEntry versionedZipEntry : entries) {
                    if (!unversionedPathToVersionedPath.containsKey(versionedZipEntry.entryNameUnversioned)) {
                        // This is the first FastZipEntry for this entry's unversioned path
                        unversionedPathToVersionedPath.put(versionedZipEntry.entryNameUnversioned,
                                versionedZipEntry.entryName);
                        unversionedZipEntriesMasked.add(versionedZipEntry);
                    } else if (log != null) {
                        log.log(unversionedPathToVersionedPath.get(versionedZipEntry.entryNameUnversioned)
                                + " masks " + versionedZipEntry.entryName);
                    }
                }

                // Override entries with version-masked entries
                entries = unversionedZipEntriesMasked;
            }
        } else {
            // A jarfile is only a multi-release jarfile if its manifest has the Multi-Release key, and the version
            // prefixes of one that does not have it name no version of anything: the JVM reads such an entry from
            // the path it is stored under, and reads the base entry for the path the prefix would have named.
            // Whether the manifest has the key is only known once the manifest has been parsed, which cannot happen
            // until the entries have been read, so the version prefix is resolved for every entry as it is read,
            // and put back here.
            for (int i = 0; i < entries.size(); i++) {
                final FastZipEntry entry = entries.get(i);
                if (!entry.entryNameUnversioned.equals(entry.entryName)) {
                    if (log != null) {
                        log.log("Found a versioned entry in a jarfile whose manifest does not have the "
                                + "\"Multi-Release\" key, so it overrides nothing: " + entry.entryName);
                    }
                    entries.set(i, entry.withVersionPrefixUnresolved());
                }
            }
        }
    }

    // -------------------------------------------------------------------------------------------------------------

    /* (non-Javadoc)
     * @see nonapi.io.github.classgraph.fastzipfilereader.ZipFileSlice#toString()
     */
    @Override
    public String toString() {
        return getPath();
    }
}
