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
import loci.common.services.ServiceFactory;
import loci.formats.ImageReader;
import loci.formats.Memoizer;
import loci.formats.in.DynamicMetadataOptions;
import loci.formats.in.OMETiffReader;
import loci.formats.meta.IMetadata;
import loci.formats.services.OMEXMLService;
import ome.units.UNITS;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ViventisReaderTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    /** Checks every plane of every series and resolution against the values written. */
    private static void assertAllPixels(ViventisReader reader, SyntheticViventisDataset d, Set<String> skipped)
            throws Exception {
        for (int s = 0; s < reader.getSeriesCount(); s++) {
            reader.setSeries(s);
            for (int r = 0; r < reader.getResolutionCount(); r++) {
                reader.setResolution(r);
                int bin = r == 0 ? 1 : d.bins[r - 1];
                for (int no = 0; no < reader.getImageCount(); no++) {
                    int[] zct = reader.getZCTCoords(no);
                    boolean missing = skipped.contains(SyntheticViventisDataset.fileName(zct[2], d.channels[zct[1]]));
                    byte[] plane = reader.openBytes(no);
                    for (int y = 0; y < reader.getSizeY(); y += 3) {
                        for (int x = 0; x < reader.getSizeX(); x += 2) {
                            int v = DataTools.bytesToInt(plane, 2 * (y * reader.getSizeX() + x), 2, true);
                            int expected = missing ? 0
                                    : SyntheticViventisDataset.value(s, zct[2], zct[1], zct[0], y * bin, x * bin);
                            assertEquals("series " + s + " res " + r + " plane " + no + " (" + x + "," + y + ")",
                                    expected, v);
                        }
                    }
                }
            }
            reader.setResolution(0);
        }
    }

    private static ViventisReader open(String id, boolean flattened) throws Exception {
        ViventisReader reader = new ViventisReader();
        reader.setFlattenedResolutions(flattened);
        reader.setId(id);
        return reader;
    }

    @Test
    public void readsPositionsChannelsTimepointsAndPyramids() throws Exception {
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        List<File> companions = d.write(folder.getRoot());
        try (ViventisReader reader = open(companions.get(1).getPath(), false)) {
            assertEquals(2, reader.getSeriesCount());
            reader.setSeries(0);
            assertEquals(d.sizeX, reader.getSizeX());
            assertEquals(d.sizeY, reader.getSizeY());
            assertEquals(d.sizeZ, reader.getSizeZ());
            assertEquals(d.channels.length, reader.getSizeC());
            assertEquals(d.sizeT, reader.getSizeT());
            assertEquals(3, reader.getResolutionCount());
            reader.setResolution(1);
            assertEquals(d.sizeX / 2, reader.getSizeX());
            reader.setResolution(2);
            assertEquals(d.sizeY / 4, reader.getSizeY());
            reader.setResolution(0);
            assertAllPixels(reader, d, Collections.emptySet());
            assertTrue("offsets taken from the JSON files", reader.offsetSources().values().stream()
                    .allMatch(s -> s == ViventisTiffFile.OffsetSource.JSON));
        }
    }

    @Test
    public void worksWithoutTheOptionalFolder() throws Exception {
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        d.offsetFiles = false;
        d.bins = new int[0];
        List<File> companions = d.write(folder.getRoot());
        try (ViventisReader reader = open(companions.get(0).getPath(), false)) {
            assertEquals(1, reader.getResolutionCount());
            assertAllPixels(reader, d, Collections.emptySet());
            assertTrue("offsets predicted", reader.offsetSources().values().stream()
                    .allMatch(s -> s == ViventisTiffFile.OffsetSource.PREDICTED));
        }
    }

    @Test
    public void ignoresOffsetFilesWhenAskedTo() throws Exception {
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        List<File> companions = d.write(folder.getRoot());
        ViventisReader reader = new ViventisReader();
        DynamicMetadataOptions options = new DynamicMetadataOptions();
        options.setBoolean(ViventisReader.USE_OFFSET_FILES_KEY, false);
        options.setBoolean(ViventisReader.USE_PYRAMIDS_KEY, false);
        options.setBoolean(ViventisReader.GROUP_POSITIONS_KEY, false);
        reader.setMetadataOptions(options);
        reader.setId(companions.get(1).getPath());
        try {
            assertEquals(1, reader.getSeriesCount());
            assertEquals(1, reader.getResolutionCount());
            assertEquals(SyntheticViventisDataset.positionName(1), reader.getSeriesMetadataValue("Position folder") == null
                    ? null : new File((String) reader.getSeriesMetadataValue("Position folder")).getName());
            reader.openBytes(7);
            assertTrue(reader.offsetSources().values().stream()
                    .allMatch(s -> s == ViventisTiffFile.OffsetSource.PREDICTED));
        } finally {
            reader.close();
        }
    }

    @Test
    public void fallsBackToTheIFDChainWhenTheLayoutIsIrregular() throws Exception {
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        d.offsetFiles = false;
        d.bins = new int[0];
        d.irregular = true;
        List<File> companions = d.write(folder.getRoot());
        try (ViventisReader reader = open(companions.get(0).getPath(), false)) {
            assertAllPixels(reader, d, Collections.emptySet());
            assertTrue(reader.offsetSources().values().stream()
                    .allMatch(s -> s == ViventisTiffFile.OffsetSource.WALKED));
        }
    }

    @Test
    public void readsCompressedStacks() throws Exception {
        for (int compression : new int[] {50000, 8}) { // Zstandard (Viventis 3.1), Deflate
            // with the _Optional folder: offsets from the JSON, compressed pyramids
            SyntheticViventisDataset d = new SyntheticViventisDataset();
            d.compression = compression;
            List<File> companions = d.write(folder.newFolder("with-offsets-" + compression));
            try (ViventisReader reader = open(companions.get(0).getPath(), false)) {
                assertEquals(3, reader.getResolutionCount());
                assertAllPixels(reader, d, Collections.emptySet());
                assertTrue(reader.offsetSources().values().stream()
                        .allMatch(s -> s == ViventisTiffFile.OffsetSource.JSON));
            }
            // without: compressed planes differ in size, no prediction, the IFD chain is read
            d.offsetFiles = false;
            d.bins = new int[0];
            companions = d.write(folder.newFolder("without-offsets-" + compression));
            try (ViventisReader reader = open(companions.get(0).getPath(), false)) {
                assertAllPixels(reader, d, Collections.emptySet());
                assertTrue(reader.offsetSources().values().stream()
                        .allMatch(s -> s == ViventisTiffFile.OffsetSource.WALKED));
            }
        }
    }

    @Test
    public void survivesABioFormatsMemoFile() throws Exception {
        // bigdataviewer-image-loaders and the Fiji importer wrap readers in a Memoizer
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        List<File> companions = d.write(folder.newFolder("data"));
        File memoDir = folder.newFolder("memo");
        Memoizer first = new Memoizer(new ViventisReader(), 0, memoDir);
        first.setFlattenedResolutions(false);
        first.setId(companions.get(0).getPath());
        assertTrue("memo saved", first.isSavedToMemo());
        first.close();
        Memoizer second = new Memoizer(new ViventisReader(), 0, memoDir);
        second.setFlattenedResolutions(false);
        try {
            second.setId(companions.get(0).getPath());
            assertTrue("memo loaded", second.isLoadedFromMemo());
            assertEquals(2, second.getSeriesCount());
            assertAllPixels((ViventisReader) second.getReader(), d, Collections.emptySet());
        } finally {
            second.close();
        }
    }

    @Test
    public void opensACompanionFileWithoutOptionalBlocks() throws Exception {
        // a hand-edited companion file without StructuredAnnotations once threw a NullPointerException
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        d.minimalCompanion = true;
        List<File> companions = d.write(folder.getRoot());
        try (ViventisReader reader = new ViventisReader()) {
            IMetadata meta = openWithMetadata(reader, companions.get(0));
            assertNull(reader.getSeriesMetadataValue("DarkOffset"));
            assertEquals(2, reader.getSeriesMetadataValue("Channel 1 view"));
            assertEquals(0, meta.getInstrumentCount());
            assertEquals("488_View2", meta.getChannelName(0, 1));
        }
        try (ViventisReader reader = open(companions.get(0).getPath(), false)) {
            assertAllPixels(reader, d, Collections.emptySet());
        }
    }

    @Test
    public void fillsMissingFilesWithZeros() throws Exception {
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        d.skippedFiles.add(SyntheticViventisDataset.fileName(2, d.channels[1]));
        List<File> companions = d.write(folder.getRoot());
        try (ViventisReader reader = open(companions.get(0).getPath(), false)) {
            assertAllPixels(reader, d, d.skippedFiles);
        }
    }

    @Test
    public void opensFromATiffFile() throws Exception {
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        List<File> companions = d.write(folder.getRoot());
        String tif = new File(companions.get(0).getParentFile(),
                SyntheticViventisDataset.fileName(0, d.channels[0])).getPath();
        ViventisReader reader = new ViventisReader();
        reader.setFlattenedResolutions(false);
        assertTrue(reader.isThisType(tif, true));
        reader.setId(tif);
        try {
            assertEquals(2, reader.getSeriesCount());
        } finally {
            reader.close();
        }
    }

    @Test
    public void metadataFromTheCompanionFile() throws Exception {
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        List<File> companions = d.write(folder.getRoot());
        OMEXMLService service = new ServiceFactory().getInstance(OMEXMLService.class);
        IMetadata meta = service.createOMEXMLMetadata();
        ViventisReader reader = new ViventisReader();
        reader.setMetadataStore(meta);
        reader.setId(companions.get(0).getPath()); // flattened resolutions: one image per level
        try {
            assertEquals(6, meta.getImageCount());
            assertEquals(SyntheticViventisDataset.positionName(0), meta.getImageName(0));
            assertEquals(0.26, meta.getPixelsPhysicalSizeX(0).value(UNITS.MICROMETER).doubleValue(), 1e-9);
            assertEquals(0.52, meta.getPixelsPhysicalSizeX(1).value(UNITS.MICROMETER).doubleValue(), 1e-9);
            assertEquals(1.0, meta.getPixelsPhysicalSizeZ(1).value(UNITS.MICROMETER).doubleValue(), 1e-9);
            assertEquals("488_View2", meta.getChannelName(3, 1));
            assertEquals(600.0, meta.getPixelsTimeIncrement(0).value(UNITS.SECOND).doubleValue(), 1e-9);
            assertEquals("CFI75 Apo 25XC W", meta.getObjectiveModel(0, 0));
            assertEquals(100.5, meta.getPlanePositionX(0, 0).value(UNITS.MICROMETER).doubleValue(), 1e-9);
            assertEquals(100L, reader.getSeriesMetadataValue("DarkOffset"));
        } finally {
            reader.close();
        }
    }

    private static IMetadata openWithMetadata(ViventisReader reader, File companion) throws Exception {
        IMetadata meta = new ServiceFactory().getInstance(OMEXMLService.class).createOMEXMLMetadata();
        reader.setMetadataStore(meta);
        reader.setId(companion.getPath()); // flattened resolutions: one image per level
        return meta;
    }

    @Test
    public void viewAndWavelengthOfRawChannels() throws Exception {
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        List<File> companions = d.write(folder.getRoot());
        try (ViventisReader reader = new ViventisReader()) {
            IMetadata meta = openWithMetadata(reader, companions.get(0));
            for (int image : new int[] {0, 1, 3}) { // position 1, its bin02 level, position 2
                assertEquals("488_View2", meta.getChannelName(image, 1)); // name kept as in the companion
                assertEquals("488", meta.getChannelFluor(image, 1));
                assertEquals(488.0, meta.getChannelExcitationWavelength(image, 1).value(UNITS.NANOMETER).doubleValue(), 1e-9);
                assertEquals("561", meta.getChannelFluor(image, 2));
                assertEquals(561.0, meta.getChannelExcitationWavelength(image, 2).value(UNITS.NANOMETER).doubleValue(), 1e-9);
            }
            assertEquals(1, reader.getSeriesMetadataValue("Channel 0 view"));
            assertEquals(2, reader.getSeriesMetadataValue("Channel 1 view"));
            assertEquals(1, reader.getSeriesMetadataValue("Channel 2 view"));
        }
        try (ViventisReader reader = open(companions.get(0).getPath(), false)) {
            reader.setSeries(1);
            assertEquals(2, reader.getSeriesMetadataValue("Channel 1 view"));
        }
    }

    @Test
    public void channelsWithoutViewAndWavelengthsFromTheCompanion() throws Exception {
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        d.positions = 1;
        d.bins = new int[0];
        d.channels = new String[] {"561", "Transmitetd_View2", "488_View1"}; // "Transmitetd": as Viventis writes it
        d.channelAttributes = new String[] {null, null,
                "Fluor=\"GFP\" ExcitationWavelength=\"490\" ExcitationWavelengthUnit=\"nm\" "
                        + "EmissionWavelength=\"510\" EmissionWavelengthUnit=\"nm\""};
        List<File> companions = d.write(folder.getRoot());
        try (ViventisReader reader = new ViventisReader()) {
            IMetadata meta = openWithMetadata(reader, companions.get(0));
            // processed data: no _ViewN, nothing derived
            assertEquals("561", meta.getChannelName(0, 0));
            assertNull(meta.getChannelFluor(0, 0));
            assertNull(meta.getChannelExcitationWavelength(0, 0));
            assertNull(reader.getSeriesMetadataValue("Channel 0 view"));
            // a view whose prefix is not a wavelength
            assertEquals("Transmitetd", meta.getChannelFluor(0, 1));
            assertNull(meta.getChannelExcitationWavelength(0, 1));
            assertEquals(2, reader.getSeriesMetadataValue("Channel 1 view"));
            // values written in the companion win over derived ones
            assertEquals("GFP", meta.getChannelFluor(0, 2));
            assertEquals(490.0, meta.getChannelExcitationWavelength(0, 2).value(UNITS.NANOMETER).doubleValue(), 1e-9);
            assertEquals(510.0, meta.getChannelEmissionWavelength(0, 2).value(UNITS.NANOMETER).doubleValue(), 1e-9);
            assertEquals(1, reader.getSeriesMetadataValue("Channel 2 view"));
        }
    }

    @Test
    public void usedFilesCoverTheDataset() throws Exception {
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        List<File> companions = d.write(folder.getRoot());
        try (ViventisReader reader = open(companions.get(0).getPath(), false)) {
            // 2 positions x (1 companion + 9 stacks x 3 levels)
            assertEquals(2 * (1 + 9 * 3), reader.getUsedFiles().length);
            Set<String> noPixels = java.util.Arrays.stream(reader.getUsedFiles(true)).collect(Collectors.toSet());
            assertEquals(2, noPixels.size());
        }
    }

    @Test
    public void imageReaderUsesItOnceRegistered() throws Exception {
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        List<File> companions = d.write(folder.getRoot());
        ViventisReader.register();
        ViventisReader.register(); // twice is harmless
        try (ImageReader reader = new ImageReader()) {
            reader.setId(companions.get(0).getPath());
            assertTrue(reader.getReader() instanceof ViventisReader);
        }
    }

    @Test
    public void leavesOtherCompanionFilesToTheOMETiffReader() throws Exception {
        SyntheticViventisDataset d = new SyntheticViventisDataset();
        d.creator = "Some other software";
        d.positions = 1;
        List<File> companions = d.write(folder.getRoot());
        assertFalse(new ViventisReader().isThisType(companions.get(0).getPath(), true));
        ViventisReader.register();
        try (ImageReader reader = new ImageReader()) {
            reader.setId(companions.get(0).getPath());
            assertTrue(reader.getReader() instanceof OMETiffReader);
        }
    }
}
