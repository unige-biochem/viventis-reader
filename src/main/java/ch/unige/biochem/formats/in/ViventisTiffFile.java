/*-
 * #%L
 * A Bio-Formats reader for Leica Viventis light-sheet datasets that opens fast, using the TIFF offsets and pyramids written by the Viventis software
 * %%
 * Copyright (C) 2026 University of Geneva
 * %%
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 * 
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 * 
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 * #L%
 */
package ch.unige.biochem.formats.in;

import loci.common.DataTools;
import loci.common.Location;
import loci.common.RandomAccessInputStream;
import loci.formats.FormatException;
import loci.formats.tiff.IFD;
import loci.formats.tiff.TiffCompression;
import loci.formats.tiff.TiffParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.IOException;

/**
 * One TIFF stack written by the Viventis software, with fast access to its planes.
 * <p>
 * The Viventis software writes each plane's IFD right after the plane's pixels, so the
 * usual way of finding plane {@code k} (following the IFD chain from the start) costs one
 * seek per plane, which is slow on a network share. This class finds the IFD of plane
 * {@code k} without walking the chain, in this order:
 * <ol>
 *     <li>from the {@code TiffOffsets/*.json} file written next to the data, when there is one;</li>
 *     <li>otherwise, if the planes are uncompressed, by prediction: IFDs after the first one are
 *     evenly spaced, so IFD {@code k} sits at {@code ifd1 + (k - 1) * stride}. Each predicted
 *     IFD is checked (entry count and pointer to the next IFD) before it is used;</li>
 *     <li>otherwise (compressed planes, or a prediction that does not check out), by walking
 *     the IFD chain once, as any TIFF
 *     reader would.</li>
 * </ol>
 * The stream is opened lazily and can be closed and reopened; the offsets found are kept.
 */
class ViventisTiffFile implements Closeable {

    private static final Logger logger = LoggerFactory.getLogger(ViventisTiffFile.class);

    /** Small buffer: an IFD fits in it, and a full plane read bypasses it (one positional read). */
    private static final int BUFFER_SIZE = 8192;

    /** How the IFD offsets of this file were found, for logging and tests. */
    enum OffsetSource { NONE, JSON, PREDICTED, WALKED }

    final String path;
    private final String offsetsJsonPath; // null if no offsets file is expected
    private final int planeCount;

    private RandomAccessInputStream in;
    private TiffParser parser;
    private boolean bigTiff;

    private OffsetSource source = OffsetSource.NONE;
    private long[] offsets;       // JSON or WALKED
    private long ifd0, ifd1, stride, entryCount; // PREDICTED

    /**
     * @param path            the TIFF file
     * @param offsetsJsonPath the Viventis offsets file of this TIFF, or {@code null} to not use one
     * @param planeCount      number of planes (IFDs) the file is expected to hold
     */
    ViventisTiffFile(String path, String offsetsJsonPath, int planeCount) {
        this.path = path;
        this.offsetsJsonPath = offsetsJsonPath;
        this.planeCount = planeCount;
    }

    synchronized OffsetSource getOffsetSource() {
        return source;
    }

    synchronized boolean isOpen() {
        return in != null;
    }

    synchronized TiffParser parser() throws IOException {
        open();
        return parser;
    }

    private void open() throws IOException {
        if (in != null) return;
        in = new RandomAccessInputStream(path, BUFFER_SIZE);
        parser = new TiffParser(in);
        parser.setDoCaching(false);
        Boolean littleEndian = parser.checkHeader();
        if (littleEndian == null) {
            close();
            throw new IOException("Not a TIFF file: " + path);
        }
        bigTiff = parser.isBigTiff();
    }

    @Override
    public synchronized void close() throws IOException {
        if (in != null) {
            in.close();
            in = null;
            parser = null;
        }
    }

    /** Returns the IFD of plane {@code k}, with its values read. */
    synchronized IFD getIFD(int k) throws IOException, FormatException {
        if (k < 0 || k >= planeCount) {
            throw new FormatException("Plane " + k + " out of range [0, " + planeCount + ") in " + path);
        }
        open();
        if (source == OffsetSource.NONE) findOffsets();
        if (source == OffsetSource.PREDICTED) {
            long offset = predictedOffset(k);
            if (offset >= 0) return parser.getIFD(offset);
            logger.warn("IFD layout of {} is not regular, reading its IFD chain", path);
            walk();
        }
        if (k >= offsets.length) {
            throw new FormatException(path + " has " + offsets.length + " IFDs, plane " + k + " requested");
        }
        return parser.getIFD(offsets[k]);
    }

    /**
     * Forgets the offsets found so far and reads the IFD chain. Called by the reader when an
     * IFD found from the offsets file or by prediction does not match the expected plane.
     */
    synchronized void walk() throws IOException {
        open();
        offsets = parser.getIFDOffsets();
        source = OffsetSource.WALKED;
    }

    private void findOffsets() throws IOException {
        if (offsetsJsonPath != null) {
            long[] fromJson = readOffsetsJson(offsetsJsonPath);
            if (fromJson != null && fromJson.length >= planeCount) {
                offsets = fromJson;
                source = OffsetSource.JSON;
                return;
            }
            if (fromJson != null) {
                logger.warn("{} lists {} offsets, {} expected: not used", offsetsJsonPath, fromJson.length, planeCount);
            }
        }
        // Prediction from the first IFDs
        ifd0 = parser.getFirstOffset();
        if (planeCount == 1) {
            offsets = new long[]{ifd0};
            source = OffsetSource.WALKED;
            return;
        }
        if (isCompressed(ifd0)) {
            // compressed planes differ in size: the IFDs are not evenly spaced
            logger.debug("{} is compressed and has no offsets file: reading its IFD chain", path);
            walk();
            return;
        }
        ifd1 = nextIFDOffset(ifd0);
        if (planeCount == 2 || ifd1 <= 0) {
            walk();
            return;
        }
        entryCount = readEntryCount(ifd1);
        long ifd2 = nextIFDOffset(ifd1);
        stride = ifd2 - ifd1;
        if (ifd2 <= 0 || stride <= 0) {
            walk();
            return;
        }
        source = OffsetSource.PREDICTED;
    }

    /** Offset of IFD k by prediction, or -1 if what is found there is not the expected IFD. */
    private long predictedOffset(int k) throws IOException {
        if (k == 0) return ifd0;
        if (k == 1) return ifd1;
        long offset = ifd1 + (k - 1) * stride;
        if (offset + 8 > in.length()) return -1;
        long count = readEntryCount(offset);
        if (count != entryCount) return -1;
        long next = readNextPointer(offset, count);
        long expectedNext = (k == planeCount - 1) ? 0 : offset + stride;
        return next == expectedNext ? offset : -1;
    }

    /** Whether the planes are compressed (Zstandard, Deflate, ...), judged from the first IFD. */
    private boolean isCompressed(long ifdOffset) throws IOException {
        IFD ifd = parser.getIFD(ifdOffset);
        try {
            return ifd != null && ifd.getCompression().getCode() > TiffCompression.UNCOMPRESSED.getCode();
        } catch (FormatException e) {
            return true; // unknown compression: do not predict either
        }
    }

    private long readEntryCount(long ifdOffset) throws IOException {
        in.seek(ifdOffset);
        return bigTiff ? in.readLong() : in.readUnsignedShort();
    }

    private long readNextPointer(long ifdOffset, long count) throws IOException {
        int base = bigTiff ? 8 : 2;
        int entrySize = bigTiff ? 20 : 12;
        in.seek(ifdOffset + base + entrySize * count);
        return bigTiff ? in.readLong() : (in.readInt() & 0xffffffffL);
    }

    private long nextIFDOffset(long ifdOffset) throws IOException {
        long count = readEntryCount(ifdOffset);
        if (count <= 0 || count > 4096) return -1;
        return readNextPointer(ifdOffset, count);
    }

    /**
     * Reads a Viventis offsets file: a JSON array of integers. Returns {@code null} if the file
     * does not exist or cannot be read.
     */
    static long[] readOffsetsJson(String jsonPath) {
        try {
            if (!new Location(jsonPath).exists()) return null;
            String text = DataTools.readFile(jsonPath);
            String[] tokens = text.replaceAll("[^0-9]+", " ").trim().split(" ");
            if (tokens.length == 1 && tokens[0].isEmpty()) return new long[0];
            long[] values = new long[tokens.length];
            for (int i = 0; i < tokens.length; i++) values[i] = Long.parseLong(tokens[i]);
            return values;
        } catch (IOException | NumberFormatException e) {
            logger.warn("Cannot read offsets file {}: {}", jsonPath, e.getMessage());
            return null;
        }
    }
}
