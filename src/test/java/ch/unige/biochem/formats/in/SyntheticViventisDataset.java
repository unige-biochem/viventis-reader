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

import io.airlift.compress.zstd.ZstdCompressor;
import loci.formats.FormatException;
import loci.formats.codec.ZlibCodec;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Writes a small dataset with the layout of the Viventis software, for tests: position folders
 * with a companion file and uncompressed BigTIFF stacks whose IFDs follow their plane's pixels,
 * and optionally the {@code _Optional} folder with TIFF offsets and pyramids.
 */
class SyntheticViventisDataset {

    int positions = 2;
    int sizeX = 37, sizeY = 23, sizeZ = 5, sizeT = 3;
    String[] channels = {"488_View1", "488_View2", "561_View1"};
    /** Extra XML attributes of each channel in the companion file (e.g. {@code ExcitationWavelength="490"}), or null. */
    String[] channelAttributes = null;
    boolean offsetFiles = true;
    int[] bins = {2, 4};
    /** Companion file without the optional blocks: annotations, instrument, objective settings. */
    boolean minimalCompanion = false;
    /** TIFF compression of the planes: 1 none, 8 Deflate, 50000 Zstandard (offered by Viventis since 3.1). */
    int compression = 1;
    /** Every IFD gets a description of a different length: the IFDs are no longer evenly spaced. */
    boolean irregular = false;
    /** Files (by name, e.g. {@code t0002_488_View1.tif}) not written, as in an interrupted acquisition. */
    Set<String> skippedFiles = new HashSet<>();
    String creator = "Leica Microsystems, Viventis Microscope Control Software, test";

    /** The value written at a pixel of the full-resolution data. */
    static int value(int position, int t, int c, int z, int y, int x) {
        return (1000 * position + 300 * t + 50 * c + 10 * z + 3 * y + x) & 0xffff;
    }

    static String positionName(int position) {
        return "Position " + (position + 1) + "_Settings 1";
    }

    static String fileName(int t, String channel) {
        return String.format("t%04d_%s.tif", t + 1, channel);
    }

    /** Writes the dataset in {@code root}; returns the companion file of each position. */
    List<File> write(File root) throws IOException {
        List<File> companions = new ArrayList<>();
        for (int p = 0; p < positions; p++) {
            File dir = new File(root, positionName(p));
            File optional = new File(root, positionName(p) + "_Optional");
            File offsets = new File(optional, "TiffOffsets");
            File pyramids = new File(optional, "Pyramids");
            File pyramidOffsets = new File(pyramids, "TiffOffsets");
            mkdirs(dir);
            if (offsetFiles) mkdirs(offsets);
            if (bins.length > 0) mkdirs(pyramidOffsets);

            List<String> uuids = new ArrayList<>();
            String companionUUID = "urn:uuid:" + UUID.randomUUID();
            for (int t = 0; t < sizeT; t++) {
                for (int c = 0; c < channels.length; c++) {
                    String name = fileName(t, channels[c]);
                    String uuid = "urn:uuid:" + UUID.randomUUID();
                    uuids.add(uuid);
                    if (skippedFiles.contains(name)) continue;
                    String description = "<OME xmlns=\"http://www.openmicroscopy.org/Schemas/OME/2016-06\" UUID=\""
                            + uuid + "\"><BinaryOnly MetadataFile=\"ome-tiff.companion.ome\" UUID=\""
                            + companionUUID + "\" /></OME>";
                    long[] ifds = writeTiff(new File(dir, name), sizeX, sizeY, 1, p, t, c, description);
                    if (offsetFiles) writeJson(new File(offsets, name.replace(".tif", ".json")), ifds);
                    for (int bin : bins) {
                        String levelName = name.replace(".tif", String.format("_bin%02d.tif", bin));
                        long[] levelIfds = writeTiff(new File(pyramids, levelName),
                                sizeX / bin, sizeY / bin, bin, p, t, c, null);
                        writeJson(new File(pyramidOffsets, levelName.replace(".tif", ".json")), levelIfds);
                    }
                }
            }
            File companion = new File(dir, "ome-tiff.companion.ome");
            writeCompanion(companion, p, uuids, companionUUID);
            companions.add(companion);
        }
        return companions;
    }

    private static void mkdirs(File dir) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
    }

    private void writeCompanion(File file, int p, List<String> uuids, String companionUUID) throws IOException {
        StringBuilder xml = new StringBuilder();
        xml.append('﻿').append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n");
        xml.append("<OME xmlns=\"http://www.openmicroscopy.org/Schemas/OME/2016-06\" UUID=\"").append(companionUUID)
                .append("\" Creator=\"").append(creator).append("\">\n");
        if (!minimalCompanion) {
            xml.append("  <StructuredAnnotations><LongAnnotation ID=\"Annotation:DarkOffset\" Namespace=\"darkOffset:metadata\">"
                    + "<Value>100</Value></LongAnnotation></StructuredAnnotations>\n");
            xml.append("  <Instrument ID=\"Instrument:0\"><Objective ID=\"Objective:0\" Model=\"CFI75 Apo 25XC W\" "
                    + "Immersion=\"Water\" NominalMagnification=\"25\" LensNA=\"1.1\" /></Instrument>\n");
        }
        xml.append("  <Image ID=\"Image:1\" Name=\"").append(positionName(p)).append("\">\n");
        if (!minimalCompanion) xml.append("    <ObjectiveSettings ID=\"Objective:0\" RefractiveIndex=\"1.333\" />\n");
        xml.append(String.format("    <Pixels ID=\"Pixels:1\" SizeT=\"%d\" SizeX=\"%d\" SizeY=\"%d\" SizeZ=\"%d\" SizeC=\"%d\" "
                        + "PhysicalSizeX=\"0.26\" PhysicalSizeXUnit=\"µm\" PhysicalSizeY=\"0.26\" PhysicalSizeYUnit=\"µm\" "
                        + "PhysicalSizeZ=\"1\" PhysicalSizeZUnit=\"µm\" TimeIncrement=\"600\" TimeIncrementUnit=\"s\" "
                        + "DimensionOrder=\"XYZCT\" Type=\"uint16\">\n",
                sizeT, sizeX, sizeY, sizeZ, channels.length));
        for (int c = 0; c < channels.length; c++) {
            String extra = channelAttributes == null || channelAttributes[c] == null ? "" : " " + channelAttributes[c];
            xml.append(String.format("      <Channel ID=\"Channel:%d\" Name=\"%s\"%s SamplesPerPixel=\"1\" />\n",
                    c + 1, channels[c], extra));
        }
        int i = 0;
        for (int t = 0; t < sizeT; t++) {
            for (int c = 0; c < channels.length; c++) {
                xml.append(String.format("      <TiffData FirstT=\"%d\" FirstC=\"%d\" FirstZ=\"0\" IFD=\"0\" PlaneCount=\"%d\">"
                                + "<UUID FileName=\"%s\">%s</UUID></TiffData>\n",
                        t, c, sizeZ, fileName(t, channels[c]), uuids.get(i++)));
            }
        }
        for (int t = 0; t < sizeT; t++) {
            xml.append(String.format("      <Plane TheT=\"%d\" TheC=\"0\" TheZ=\"0\" DeltaT=\"%d\" DeltaTUnit=\"s\" "
                    + "PositionX=\"100.5\" PositionXUnit=\"µm\" PositionY=\"-20\" PositionYUnit=\"µm\" "
                    + "PositionZ=\"40\" PositionZUnit=\"µm\" />\n", t, 600 * t));
        }
        xml.append("    </Pixels>\n  </Image>\n</OME>\n");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            w.write(xml.toString());
        }
    }

    private static void writeJson(File file, long[] offsets) throws IOException {
        StringBuilder json = new StringBuilder("[\n");
        for (int i = 0; i < offsets.length; i++) {
            json.append("  ").append(offsets[i]).append(i < offsets.length - 1 ? ",\n" : "\n");
        }
        json.append("]");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            w.write(json.toString());
        }
    }

    /**
     * Writes a little-endian BigTIFF stack of {@link #sizeZ} planes, each IFD right after its
     * plane's pixels, values sampled every {@code bin} pixels. Returns the IFD offsets.
     */
    private long[] writeTiff(File file, int w, int h, int bin, int p, int t, int c, String description)
            throws IOException {
        long[] ifds = new long[sizeZ];
        byte[][] planes = new byte[sizeZ][];
        for (int z = 0; z < sizeZ; z++) {
            ByteBuffer data = le(w * h * 2);
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    data.putShort((short) value(p, t, c, z, y * bin, x * bin));
                }
            }
            planes[z] = compress(data.array());
        }
        try (OutputStream out = new FileOutputStream(file)) {
            long pos = 0;
            ByteBuffer header = le(16);
            header.put((byte) 'I').put((byte) 'I').putShort((short) 43).putShort((short) 8).putShort((short) 0);
            header.putLong(16 + planes[0].length); // first IFD right after the first plane
            pos += write(out, header);
            for (int z = 0; z < sizeZ; z++) {
                long dataOffset = pos;
                out.write(planes[z]);
                pos += planes[z].length;

                String desc = z == 0 ? description : null;
                if (irregular) desc = (desc == null ? "" : desc) + "plane " + z + new String(new char[z * 7]).replace('\0', ' ');
                byte[] descBytes = desc == null ? null : (desc + '\0').getBytes(StandardCharsets.UTF_8);
                int nEntries = descBytes == null ? 10 : 11;
                long ifdOffset = pos;
                ifds[z] = ifdOffset;
                long ifdSize = 8 + 20L * nEntries + 8;
                long descOffset = ifdOffset + ifdSize;
                long nextData = descOffset + (descBytes == null ? 0 : descBytes.length);
                long nextIfd = z == sizeZ - 1 ? 0 : nextData + planes[z + 1].length;

                ByteBuffer ifd = le((int) ifdSize);
                ifd.putLong(nEntries);
                entry(ifd, 256, 4, 1, w);
                entry(ifd, 257, 4, 1, h);
                entry(ifd, 258, 3, 1, 16);
                entry(ifd, 259, 3, 1, compression);
                entry(ifd, 262, 3, 1, 1);
                if (descBytes != null) entry(ifd, 270, 2, descBytes.length, descOffset);
                entry(ifd, 273, 16, 1, dataOffset);
                entry(ifd, 277, 3, 1, 1);
                entry(ifd, 278, 4, 1, h);
                entry(ifd, 279, 16, 1, planes[z].length);
                entry(ifd, 284, 3, 1, 1);
                ifd.putLong(nextIfd);
                pos += write(out, ifd);
                if (descBytes != null) {
                    out.write(descBytes);
                    pos += descBytes.length;
                }
            }
        }
        return ifds;
    }

    private byte[] compress(byte[] plane) throws IOException {
        try {
            switch (compression) {
                case 1: return plane;
                case 8: return new ZlibCodec().compress(plane, null);
                case 50000: {
                    // Bio-Formats decodes Zstandard with aircompressor but does not encode it
                    ZstdCompressor zstd = new ZstdCompressor();
                    byte[] out = new byte[zstd.maxCompressedLength(plane.length)];
                    int n = zstd.compress(plane, 0, plane.length, out, 0, out.length);
                    return Arrays.copyOf(out, n);
                }
                default: throw new IOException("Compression " + compression + " not written by this test dataset");
            }
        } catch (FormatException e) {
            throw new IOException(e);
        }
    }

    private static void entry(ByteBuffer b, int tag, int type, long count, long value) {
        b.putShort((short) tag).putShort((short) type).putLong(count);
        int start = b.position();
        switch (type) {
            case 3: b.putShort((short) value); break;
            case 4: b.putInt((int) value); break;
            default: b.putLong(value);
        }
        b.position(start + 8);
    }

    private static ByteBuffer le(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static int write(OutputStream out, ByteBuffer b) throws IOException {
        out.write(b.array());
        return b.capacity();
    }
}
