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
import loci.common.RandomAccessInputStream;
import loci.common.services.DependencyException;
import loci.common.services.ServiceException;
import loci.common.services.ServiceFactory;
import loci.formats.ClassList;
import loci.formats.CoreMetadata;
import loci.formats.CoreMetadataList;
import loci.formats.FormatException;
import loci.formats.FormatTools;
import loci.formats.IFormatReader;
import loci.formats.ImageReader;
import loci.formats.MetadataTools;
import loci.formats.SubResolutionFormatReader;
import loci.formats.in.DynamicMetadataOptions;
import loci.formats.in.MetadataOptions;
import loci.formats.meta.MetadataStore;
import loci.formats.ome.OMEXMLMetadata;
import loci.formats.services.OMEXMLService;
import loci.formats.tiff.IFD;
import loci.formats.tiff.TiffParser;
import ome.units.quantity.Length;
import ome.xml.model.primitives.NonNegativeInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Bio-Formats reader for datasets written by the Leica Viventis software (microscope control and
 * post-processing), in the "OME-TIFF stacks" format:
 * <pre>
 * &lt;acquisition&gt;/
 *   Position 1_Settings 1/
 *     ome-tiff.companion.ome        OME-XML for the whole position (binary-only OME-TIFF set)
 *     t0001_488_View1.tif ...       one BigTIFF stack (all Z planes) per timepoint and channel
 *   Position 1_Settings 1_Optional/ (optional)
 *     TiffOffsets/t0001_488_View1.json           IFD offsets of each stack
 *     Pyramids/t0001_488_View1_bin02.tif ...     downsampled stacks, one file per level
 *     Pyramids/TiffOffsets/t0001_488_View1_bin02.json
 *   Position 2_Settings 1/ ...
 * </pre>
 * The files are standard OME-TIFF, but opening them with Bio-Formats' OME-TIFF reader is slow:
 * it reads the IFD chain of every file, and the Viventis software writes each plane's IFD after
 * its pixels, so that is one seek per plane. This reader parses the companion files only and
 * finds the planes without walking the IFD chains (see {@link ViventisTiffFile}).
 * <p>
 * What it exposes:
 * <ul>
 *     <li>one series per position folder of the acquisition (option {@link #GROUP_POSITIONS_KEY});</li>
 *     <li>the pyramid levels of the {@code _Optional/Pyramids} folder as resolution levels
 *     (option {@link #USE_PYRAMIDS_KEY});</li>
 *     <li>channels as the companion file lists them: in a raw acquisition each view is a
 *     channel ({@code 488_View1}, {@code 488_View2}, ...);</li>
 *     <li>planes whose file is missing (interrupted acquisition) are filled with zeros.</li>
 * </ul>
 * Everything works without the {@code _Optional} folder: offsets are then predicted, and there
 * is no pyramid.
 * <p>
 * Bio-Formats only knows the readers listed in its {@code readers.txt}. Until this one is listed
 * there, call {@link #register()} once (Fiji does it at startup through
 * {@link ViventisReaderService}), or use the reader directly.
 */
public class ViventisReader extends SubResolutionFormatReader {

    private static final Logger logger = LoggerFactory.getLogger(ViventisReader.class);

    // -- Options --

    /** Exposes all position folders of the acquisition as series (default), or only the opened one. */
    public static final String GROUP_POSITIONS_KEY = "viventis.group_positions";
    public static final boolean GROUP_POSITIONS_DEFAULT = true;

    /** Uses the {@code TiffOffsets/*.json} files when present (default). Off: offsets are predicted. */
    public static final String USE_OFFSET_FILES_KEY = "viventis.use_offset_files";
    public static final boolean USE_OFFSET_FILES_DEFAULT = true;

    /** Exposes the {@code Pyramids} folder as resolution levels (default). */
    public static final String USE_PYRAMIDS_KEY = "viventis.use_pyramids";
    public static final boolean USE_PYRAMIDS_DEFAULT = true;

    // -- Layout of a Viventis dataset --

    public static final String COMPANION_SUFFIX = "companion.ome";
    public static final String DEFAULT_COMPANION = "ome-tiff.companion.ome";
    static final String OPTIONAL_SUFFIX = "_Optional";
    static final String OFFSETS_FOLDER = "TiffOffsets";
    static final String PYRAMIDS_FOLDER = "Pyramids";
    private static final String VIVENTIS_SIGNATURE = "Viventis";
    private static final Pattern POSITION_NUMBER = Pattern.compile("Position\\s*(\\d+)");
    private static final Pattern BIN_SUFFIX = Pattern.compile("_(bin(\\d+))\\.tif$");
    /** Channel of a raw acquisition: {@code 488_View1}, {@code Transmitetd_View2} (sic). */
    private static final Pattern CHANNEL_VIEW = Pattern.compile("^(.*?)_View(\\d+)$");
    private static final Pattern WAVELENGTH = Pattern.compile("^\\d+$");

    /** At most this many TIFF files are kept open at once. */
    private static final int MAX_OPEN_FILES = 64;

    // -- Fields --

    // transient: not in a Bio-Formats memo file (Memoizer); recreated empty by the constructor
    private transient OMEXMLService service;
    private List<Position> positions = new ArrayList<>();
    /** All TIFF files touched so far, by path: they keep their offsets once found. */
    private final transient Map<String, ViventisTiffFile> tiffFiles = new HashMap<>();
    /** The TIFF files whose stream is open, least recently used first. */
    private final transient LinkedHashMap<String, ViventisTiffFile> openTiffFiles =
            new LinkedHashMap<String, ViventisTiffFile>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ViventisTiffFile> eldest) {
                    if (size() <= MAX_OPEN_FILES) return false;
                    try {
                        eldest.getValue().close();
                    } catch (IOException e) {
                        logger.debug("Cannot close {}", eldest.getKey(), e);
                    }
                    return true;
                }
            };
    private final transient Set<String> missingFiles = new HashSet<>();

    /** One position folder: one series. */
    static final class Position {
        String name;
        // paths as strings: java.io.File cannot be serialized to a memo file on Java 17+
        String dir;
        String optionalDir;
        String companion;
        /** Per level-0 plane index: file name in {@link #dir}, or null if the companion lists none. */
        String[] planeFile;
        /** Per level-0 plane index: IFD index of the plane in its file. */
        int[] planeIfd;
        /** Number of planes (IFDs) per file, by file name. */
        Map<String, Integer> planesPerFile = new HashMap<>();
        /** Pyramid levels, finest first: the file suffix ({@code bin02}) of each level. */
        List<String> levels = new ArrayList<>();
        /** Pyramid levels: the XY binning of each level (2 for {@code bin02}). */
        List<Integer> levelBinning = new ArrayList<>();
        boolean offsetsFolder;        // _Optional/TiffOffsets exists
        boolean pyramidOffsetsFolder; // _Optional/Pyramids/TiffOffsets exists
    }

    // -- Constructor --

    public ViventisReader() {
        super("Leica Viventis", new String[]{COMPANION_SUFFIX, "tif", "tiff"});
        suffixSufficient = false;
        suffixNecessary = true;
        hasCompanionFiles = true;
        domains = new String[]{FormatTools.LM_DOMAIN};
        datasetDescription = "A Viventis acquisition folder: one 'Position N_Settings M' folder per "
                + "position, each with an ome-tiff.companion.ome file and one TIFF per "
                + "timepoint and channel, plus an optional '_Optional' folder with "
                + "TIFF offsets and pyramids";
    }

    // -- Registration --

    /**
     * Puts this reader first in Bio-Formats' default reader list, so that
     * {@code new ImageReader()} - and Fiji's Bio-Formats importer - use it for Viventis
     * datasets instead of the OME-TIFF reader. Does nothing if it is already registered.
     */
    public static synchronized void register() {
        ClassList<IFormatReader> defaults = ImageReader.getDefaultReaderClasses();
        if (Arrays.asList(defaults.getClasses()).contains(ViventisReader.class)) return;
        defaults.addClass(0, ViventisReader.class);
        logger.debug("ViventisReader registered in the Bio-Formats default reader list");
    }

    // -- IFormatReader API methods --

    @Override
    public boolean isThisType(String name, boolean open) {
        if (!open) return false; // the suffixes are shared with the OME-TIFF reader
        File file = new File(name).getAbsoluteFile();
        String companion;
        if (checkSuffix(name, COMPANION_SUFFIX)) {
            companion = file.getPath();
        } else if (checkSuffix(name, new String[]{"tif", "tiff"})) {
            File dir = file.getParentFile();
            if (dir == null) return false;
            File candidate = new File(dir, DEFAULT_COMPANION);
            if (!candidate.isFile()) return false;
            companion = candidate.getPath();
        } else {
            return false;
        }
        return isViventisCompanion(companion);
    }

    @Override
    public boolean isSingleFile(String id) {
        return false;
    }

    @Override
    public int fileGroupOption(String id) {
        return FormatTools.MUST_GROUP;
    }

    @Override
    public int getOptimalTileWidth() {
        FormatTools.assertId(currentId, true, 1);
        return getSizeX();
    }

    @Override
    public int getOptimalTileHeight() {
        FormatTools.assertId(currentId, true, 1);
        return getSizeY(); // one strip per plane
    }

    @Override
    public byte[] openBytes(int no, byte[] buf, int x, int y, int w, int h)
            throws FormatException, IOException {
        FormatTools.checkPlaneParameters(this, no, buf.length, x, y, w, h);
        Position position = positions.get(series);
        String fileName = position.planeFile[no];
        if (fileName == null) {
            Arrays.fill(buf, getFillColor());
            return buf;
        }
        ViventisTiffFile tiff = tiffFile(position, fileName, resolution);
        if (missingFiles.contains(tiff.path)) {
            Arrays.fill(buf, getFillColor());
            return buf;
        }
        IFD ifd;
        try {
            ifd = tiff.getIFD(position.planeIfd[no]);
        } catch (IOException e) {
            if (!new File(tiff.path).exists()) {
                logger.warn("Missing file {}: its planes are filled with zeros", tiff.path);
                missingFiles.add(tiff.path);
                Arrays.fill(buf, getFillColor());
                return buf;
            }
            throw e;
        }
        if (!matchesCurrentPlane(ifd)) {
            logger.warn("{}: IFD from {} offsets does not match the expected plane, reading the IFD chain",
                    tiff.path, tiff.getOffsetSource());
            tiff.walk();
            ifd = tiff.getIFD(position.planeIfd[no]);
            if (!matchesCurrentPlane(ifd)) {
                throw new FormatException("Plane " + no + " of " + tiff.path + " is "
                        + ifd.getImageWidth() + " x " + ifd.getImageLength() + ", expected "
                        + getSizeX() + " x " + getSizeY());
            }
        }
        tiff.parser().getSamples(ifd, buf, x, y, w, h);
        return buf;
    }

    @Override
    public String[] getSeriesUsedFiles(boolean noPixels) {
        FormatTools.assertId(currentId, true, 1);
        Position position = positions.get(series);
        Set<String> files = new LinkedHashSet<>();
        files.add(position.companion);
        if (!noPixels) {
            for (String fileName : position.planesPerFile.keySet()) {
                files.add(new File(position.dir, fileName).getAbsolutePath());
                for (int level = 1; level <= position.levels.size(); level++) {
                    files.add(levelFile(position, fileName, level).getAbsolutePath());
                }
            }
        }
        return files.toArray(new String[0]);
    }

    @Override
    public void close(boolean fileOnly) throws IOException {
        for (ViventisTiffFile tiff : tiffFiles.values()) tiff.close();
        openTiffFiles.clear();
        if (!fileOnly) {
            tiffFiles.clear();
            missingFiles.clear();
            positions = new ArrayList<>();
        }
        super.close(fileOnly);
    }

    @Override
    protected ArrayList<String> getAvailableOptions() {
        ArrayList<String> options = super.getAvailableOptions();
        options.add(GROUP_POSITIONS_KEY);
        options.add(USE_OFFSET_FILES_KEY);
        options.add(USE_PYRAMIDS_KEY);
        return options;
    }

    // -- Internal FormatReader API methods --

    @Override
    protected void initFile(String id) throws FormatException, IOException {
        super.initFile(id);
        try {
            service = new ServiceFactory().getInstance(OMEXMLService.class);
        } catch (DependencyException e) {
            throw new FormatException("Cannot create the OME-XML service", e);
        }

        File idFile = new File(id).getAbsoluteFile();
        File companionFile = checkSuffix(id, COMPANION_SUFFIX)
                ? idFile : new File(idFile.getParentFile(), DEFAULT_COMPANION);
        File openedDir = companionFile.getParentFile();

        List<File> positionDirs = getBoolean(GROUP_POSITIONS_KEY, GROUP_POSITIONS_DEFAULT)
                ? findPositionFolders(openedDir) : Collections.singletonList(openedDir);

        boolean useOffsetFiles = getBoolean(USE_OFFSET_FILES_KEY, USE_OFFSET_FILES_DEFAULT);
        boolean usePyramids = getBoolean(USE_PYRAMIDS_KEY, USE_PYRAMIDS_DEFAULT);

        core = new CoreMetadataList();
        positions = new ArrayList<>();
        List<OMEXMLMetadata> omes = new ArrayList<>();
        for (File dir : positionDirs) {
            File companion = dir.equals(openedDir) ? companionFile : findCompanion(dir);
            if (companion == null) continue;
            OMEXMLMetadata ome = parseCompanion(companion);
            Position position = new Position();
            position.name = dir.getName();
            position.dir = dir.getPath();
            position.optionalDir = new File(dir.getParentFile(), dir.getName() + OPTIONAL_SUFFIX).getPath();
            position.companion = companion.getAbsolutePath();
            CoreMetadata level0 = readCoreMetadata(ome, position);
            mapPlanes(ome, position, level0);
            position.offsetsFolder = useOffsetFiles
                    && new File(position.optionalDir, OFFSETS_FOLDER).isDirectory();

            core.add(level0);
            int series = core.size() - 1;
            if (usePyramids) addPyramidLevels(position, level0, series, useOffsetFiles);
            level0.resolutionCount = 1 + position.levels.size();
            positions.add(position);
            omes.add(ome);
        }
        if (positions.isEmpty()) {
            throw new FormatException("No Viventis position folder found for " + id);
        }
        populateMetadataStore(omes);
    }

    // -- Helpers: dataset layout --

    private boolean getBoolean(String key, boolean defaultValue) {
        MetadataOptions options = getMetadataOptions();
        if (options instanceof DynamicMetadataOptions) {
            return ((DynamicMetadataOptions) options).getBoolean(key, defaultValue);
        }
        return defaultValue;
    }

    static boolean isViventisCompanion(String path) {
        try (RandomAccessInputStream s = new RandomAccessInputStream(path, 4096)) {
            String head = s.readString((int) Math.min(4096, s.length()));
            return head.contains("<OME") && head.contains(VIVENTIS_SIGNATURE);
        } catch (IOException e) {
            return false;
        }
    }

    /** The companion file of a position folder, or null. */
    static File findCompanion(File dir) {
        File standard = new File(dir, DEFAULT_COMPANION);
        if (standard.isFile()) return standard;
        File[] candidates = dir.listFiles((d, name) -> name.toLowerCase().endsWith("." + COMPANION_SUFFIX));
        if (candidates == null || candidates.length == 0) return null;
        Arrays.sort(candidates);
        return candidates[0];
    }

    /** The position folders next to the opened one, which is always included, in natural order. */
    static List<File> findPositionFolders(File openedDir) {
        File root = openedDir.getParentFile();
        if (root == null) return Collections.singletonList(openedDir);
        File[] dirs = root.listFiles(f -> f.isDirectory()
                && !f.getName().endsWith(OPTIONAL_SUFFIX)
                && (f.equals(openedDir) || findCompanion(f) != null));
        if (dirs == null || dirs.length == 0) return Collections.singletonList(openedDir);
        List<File> list = new ArrayList<>(Arrays.asList(dirs));
        list.sort((a, b) -> {
            int na = positionNumber(a.getName()), nb = positionNumber(b.getName());
            if (na != nb) return Integer.compare(na, nb);
            return a.getName().compareTo(b.getName());
        });
        return list;
    }

    private static int positionNumber(String name) {
        Matcher m = POSITION_NUMBER.matcher(name);
        return m.find() ? Integer.parseInt(m.group(1)) : Integer.MAX_VALUE;
    }

    private static String baseName(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? fileName : fileName.substring(0, dot);
    }

    private static File levelFile(Position position, String fileName, int level) {
        if (level == 0) return new File(position.dir, fileName);
        String suffix = position.levels.get(level - 1);
        return new File(new File(position.optionalDir, PYRAMIDS_FOLDER), baseName(fileName) + "_" + suffix + ".tif");
    }

    private static String offsetsFile(Position position, String fileName, int level) {
        if (level == 0) {
            if (!position.offsetsFolder) return null;
            return new File(new File(position.optionalDir, OFFSETS_FOLDER), baseName(fileName) + ".json").getPath();
        }
        if (!position.pyramidOffsetsFolder) return null;
        File folder = new File(new File(position.optionalDir, PYRAMIDS_FOLDER), OFFSETS_FOLDER);
        return new File(folder, baseName(fileName) + "_" + position.levels.get(level - 1) + ".json").getPath();
    }

    private ViventisTiffFile tiffFile(Position position, String fileName, int level) {
        String path = levelFile(position, fileName, level).getPath();
        ViventisTiffFile tiff = tiffFiles.get(path);
        if (tiff == null) {
            tiff = new ViventisTiffFile(path, offsetsFile(position, fileName, level),
                    position.planesPerFile.get(fileName));
            tiffFiles.put(path, tiff);
        }
        openTiffFiles.put(path, tiff); // marks it as most recently used, may close the eldest
        return tiff;
    }

    /** How the offsets of each TIFF file read so far were found, by path. For tests. */
    Map<String, ViventisTiffFile.OffsetSource> offsetSources() {
        Map<String, ViventisTiffFile.OffsetSource> sources = new HashMap<>();
        tiffFiles.forEach((path, tiff) -> sources.put(path, tiff.getOffsetSource()));
        return sources;
    }

    private boolean matchesCurrentPlane(IFD ifd) throws FormatException {
        return ifd != null && ifd.getImageWidth() == getSizeX() && ifd.getImageLength() == getSizeY();
    }

    // -- Helpers: metadata --

    private OMEXMLMetadata parseCompanion(File companion) throws IOException, FormatException {
        String xml = DataTools.readFile(companion.getAbsolutePath());
        if (!xml.isEmpty() && xml.charAt(0) == '﻿') xml = xml.substring(1); // UTF-8 BOM
        try {
            OMEXMLMetadata ome = service.createOMEXMLMetadata(xml);
            if (ome.getImageCount() < 1) throw new FormatException("No Image in " + companion);
            if (ome.getImageCount() > 1) {
                logger.warn("{} describes {} images, only the first one is read", companion, ome.getImageCount());
            }
            return ome;
        } catch (ServiceException e) {
            throw new FormatException("Cannot parse " + companion, e);
        }
    }

    private CoreMetadata readCoreMetadata(OMEXMLMetadata ome, Position position) {
        CoreMetadata m = new CoreMetadata();
        m.sizeX = ome.getPixelsSizeX(0).getValue();
        m.sizeY = ome.getPixelsSizeY(0).getValue();
        m.sizeZ = ome.getPixelsSizeZ(0).getValue();
        m.sizeC = ome.getPixelsSizeC(0).getValue();
        m.sizeT = ome.getPixelsSizeT(0).getValue();
        m.dimensionOrder = ome.getPixelsDimensionOrder(0).getValue();
        m.pixelType = FormatTools.pixelTypeFromString(ome.getPixelsType(0).getValue());
        m.bitsPerPixel = FormatTools.getBytesPerPixel(m.pixelType) * 8;
        m.imageCount = m.sizeZ * m.sizeC * m.sizeT;
        m.littleEndian = true; // checked against the first TIFF in mapPlanes
        m.rgb = false;
        m.interleaved = false;
        m.indexed = false;
        m.falseColor = false;
        m.metadataComplete = true;
        m.orderCertain = true;
        return m;
    }

    /** Fills planeFile and planeIfd from the TiffData elements, and reads the first TIFF header. */
    private void mapPlanes(OMEXMLMetadata ome, Position position, CoreMetadata m)
            throws IOException, FormatException {
        position.planeFile = new String[m.imageCount];
        position.planeIfd = new int[m.imageCount];
        Map<String, String> interned = new HashMap<>();
        for (int td = 0; td < ome.getTiffDataCount(0); td++) {
            final int tiffData = td;
            String fileName = optional(() -> ome.getUUIDFileName(0, tiffData));
            if (fileName == null) continue;
            fileName = interned.computeIfAbsent(fileName, k -> k);
            int z = value(ome.getTiffDataFirstZ(0, td));
            int c = value(ome.getTiffDataFirstC(0, td));
            int t = value(ome.getTiffDataFirstT(0, td));
            int ifd = value(ome.getTiffDataIFD(0, td));
            int count = ome.getTiffDataPlaneCount(0, td) == null ? 1 : ome.getTiffDataPlaneCount(0, td).getValue();
            int start = FormatTools.getIndex(m.dimensionOrder, m.sizeZ, m.sizeC, m.sizeT, m.imageCount, z, c, t);
            for (int k = 0; k < count && start + k < m.imageCount; k++) {
                position.planeFile[start + k] = fileName;
                position.planeIfd[start + k] = ifd + k;
            }
            position.planesPerFile.merge(fileName, ifd + count, Math::max);
        }
        // Byte order and size from the first file: one small read
        for (int no = 0; no < m.imageCount; no++) {
            if (position.planeFile[no] == null) continue;
            File first = new File(position.dir, position.planeFile[no]);
            if (!first.isFile()) continue;
            IFD ifd = readFirstIFD(first.getPath());
            m.littleEndian = ifd.isLittleEndian();
            if (ifd.getImageWidth() != m.sizeX || ifd.getImageLength() != m.sizeY) {
                throw new FormatException(first + " is " + ifd.getImageWidth() + " x " + ifd.getImageLength()
                        + ", the companion file says " + m.sizeX + " x " + m.sizeY);
            }
            return;
        }
        logger.warn("No TIFF file found for {}", position.dir);
    }

    private static int value(NonNegativeInteger v) {
        return v == null ? 0 : v.getValue();
    }

    private static IFD readFirstIFD(String path) throws IOException {
        try (RandomAccessInputStream s = new RandomAccessInputStream(path, 8192)) {
            TiffParser parser = new TiffParser(s);
            parser.setDoCaching(false);
            IFD ifd = parser.getFirstIFD();
            if (ifd == null) throw new IOException("Not a TIFF file: " + path);
            return ifd;
        }
    }

    /** Adds the levels of the Pyramids folder whose first file exists, finest first. */
    private void addPyramidLevels(Position position, CoreMetadata level0, int series, boolean useOffsetFiles)
            throws IOException, FormatException {
        File pyramids = new File(position.optionalDir, PYRAMIDS_FOLDER);
        String firstFile = null;
        for (String f : position.planeFile) if (f != null) { firstFile = f; break; }
        if (firstFile == null || !pyramids.isDirectory()) return;
        String prefix = baseName(firstFile) + "_bin";
        String[] names = pyramids.list((d, name) -> name.startsWith(prefix));
        if (names == null) return;
        TreeMap<Integer, String> bins = new TreeMap<>();
        for (String name : names) {
            Matcher matcher = BIN_SUFFIX.matcher(name);
            if (matcher.find() && name.equals(prefix + matcher.group(2) + ".tif")) {
                bins.put(Integer.parseInt(matcher.group(2)), matcher.group(1));
            }
        }
        position.pyramidOffsetsFolder = useOffsetFiles && new File(pyramids, OFFSETS_FOLDER).isDirectory();
        for (Map.Entry<Integer, String> bin : bins.entrySet()) {
            String suffix = bin.getValue();
            File file = new File(pyramids, baseName(firstFile) + "_" + suffix + ".tif");
            IFD ifd = readFirstIFD(file.getPath());
            CoreMetadata level = new CoreMetadata(level0);
            level.sizeX = (int) ifd.getImageWidth();
            level.sizeY = (int) ifd.getImageLength();
            level.littleEndian = ifd.isLittleEndian();
            level.resolutionCount = 1;
            if (ifd.getPixelType() != level0.pixelType) {
                logger.warn("Pyramid level {} of {} has another pixel type: pyramid not used", suffix, position.name);
                return;
            }
            position.levels.add(suffix);
            position.levelBinning.add(bin.getKey());
            core.add(series, level);
        }
    }

    private void populateMetadataStore(List<OMEXMLMetadata> omes) {
        MetadataStore store = makeFilterMetadata();
        MetadataTools.populatePixels(store, this, false, false);
        boolean full = getMetadataOptions().getMetadataLevel() != loci.formats.in.MetadataLevel.MINIMUM;
        for (int s = 0; s < positions.size(); s++) {
            Position position = positions.get(s);
            OMEXMLMetadata ome = omes.get(s);
            int nImages = hasFlattenedResolutions() ? core.size(s) : 1;
            for (int r = 0; r < nImages; r++) {
                int image = hasFlattenedResolutions() ? core.flattenedIndex(s, r) : s;
                String name = r == 0 ? position.name : position.name + " (" + position.levels.get(r - 1) + ")";
                store.setImageName(name, image);
                copyImageMetadata(ome, store, image, r);
            }
            if (full) addSeriesMetadata(ome, position, s);
        }
    }

    private void copyImageMetadata(OMEXMLMetadata ome, MetadataStore store, int image, int level) {
        // physical sizes: pyramid levels are binned in XY only
        int s = seriesOfImage(image);
        double factorX = level == 0 ? 1 : positions.get(s).levelBinning.get(level - 1);
        double factorY = factorX;
        if (ome.getPixelsPhysicalSizeX(0) != null) {
            store.setPixelsPhysicalSizeX(FormatTools.createLength(
                    ome.getPixelsPhysicalSizeX(0).value().doubleValue() * factorX,
                    ome.getPixelsPhysicalSizeX(0).unit()), image);
        }
        if (ome.getPixelsPhysicalSizeY(0) != null) {
            store.setPixelsPhysicalSizeY(FormatTools.createLength(
                    ome.getPixelsPhysicalSizeY(0).value().doubleValue() * factorY,
                    ome.getPixelsPhysicalSizeY(0).unit()), image);
        }
        if (ome.getPixelsPhysicalSizeZ(0) != null) store.setPixelsPhysicalSizeZ(ome.getPixelsPhysicalSizeZ(0), image);
        if (ome.getPixelsTimeIncrement(0) != null) store.setPixelsTimeIncrement(ome.getPixelsTimeIncrement(0), image);
        if (ome.getImageAcquisitionDate(0) != null) store.setImageAcquisitionDate(ome.getImageAcquisitionDate(0), image);

        for (int c = 0; c < ome.getChannelCount(0); c++) {
            String channelName = ome.getChannelName(0, c);
            if (channelName != null) store.setChannelName(channelName, image, c);
            if (ome.getChannelColor(0, c) != null) store.setChannelColor(ome.getChannelColor(0, c), image, c);
            // a value written in the companion file wins over one derived from the channel name
            String fluor = ome.getChannelFluor(0, c);
            Length excitation = ome.getChannelExcitationWavelength(0, c);
            Matcher view = channelName == null ? null : CHANNEL_VIEW.matcher(channelName);
            if (view != null && view.matches()) {
                String prefix = view.group(1);
                if (fluor == null) fluor = prefix;
                if (excitation == null && WAVELENGTH.matcher(prefix).matches()) {
                    excitation = FormatTools.getWavelength(Double.valueOf(prefix));
                }
            }
            if (fluor != null) store.setChannelFluor(fluor, image, c);
            if (excitation != null) store.setChannelExcitationWavelength(excitation, image, c);
            if (ome.getChannelEmissionWavelength(0, c) != null) {
                store.setChannelEmissionWavelength(ome.getChannelEmissionWavelength(0, c), image, c);
            }
        }
        for (int p = 0; p < ome.getPlaneCount(0); p++) {
            store.setPlaneTheZ(ome.getPlaneTheZ(0, p), image, p);
            store.setPlaneTheC(ome.getPlaneTheC(0, p), image, p);
            store.setPlaneTheT(ome.getPlaneTheT(0, p), image, p);
            if (ome.getPlaneDeltaT(0, p) != null) store.setPlaneDeltaT(ome.getPlaneDeltaT(0, p), image, p);
            if (ome.getPlanePositionX(0, p) != null) store.setPlanePositionX(ome.getPlanePositionX(0, p), image, p);
            if (ome.getPlanePositionY(0, p) != null) store.setPlanePositionY(ome.getPlanePositionY(0, p), image, p);
            if (ome.getPlanePositionZ(0, p) != null) store.setPlanePositionZ(ome.getPlanePositionZ(0, p), image, p);
        }

        if (ome.getInstrumentCount() > 0 && ome.getObjectiveCount(0) > 0) {
            String instrumentID = MetadataTools.createLSID("Instrument", image);
            String objectiveID = MetadataTools.createLSID("Objective", image, 0);
            store.setInstrumentID(instrumentID, image);
            store.setObjectiveID(objectiveID, image, 0);
            if (ome.getObjectiveModel(0, 0) != null) store.setObjectiveModel(ome.getObjectiveModel(0, 0), image, 0);
            if (ome.getObjectiveImmersion(0, 0) != null) store.setObjectiveImmersion(ome.getObjectiveImmersion(0, 0), image, 0);
            if (ome.getObjectiveLensNA(0, 0) != null) store.setObjectiveLensNA(ome.getObjectiveLensNA(0, 0), image, 0);
            if (ome.getObjectiveNominalMagnification(0, 0) != null) {
                store.setObjectiveNominalMagnification(ome.getObjectiveNominalMagnification(0, 0), image, 0);
            }
            store.setImageInstrumentRef(instrumentID, image);
            store.setObjectiveSettingsID(objectiveID, image);
            Double refractiveIndex = optional(() -> ome.getObjectiveSettingsRefractiveIndex(0));
            if (refractiveIndex != null) store.setObjectiveSettingsRefractiveIndex(refractiveIndex, image);
        }
    }

    private int seriesOfImage(int image) {
        return hasFlattenedResolutions() ? core.flattenedIndexes(image)[0] : image;
    }

    /** Viventis annotations (dark offset, shading correction, ...) and the layout found. */
    private void addSeriesMetadata(OMEXMLMetadata ome, Position position, int s) {
        Map<String, Object> meta = core.get(s, 0).seriesMetadata;
        for (int i = 0; i < count(ome::getLongAnnotationCount); i++) {
            meta.put(annotationKey(ome.getLongAnnotationID(i)), ome.getLongAnnotationValue(i));
        }
        for (int i = 0; i < count(ome::getXMLAnnotationCount); i++) {
            meta.put(annotationKey(ome.getXMLAnnotationID(i)), ome.getXMLAnnotationValue(i));
        }
        // the view of each channel of a raw acquisition (key "Channel 0 view", channel index from 0)
        for (int c = 0; c < ome.getChannelCount(0); c++) {
            String channelName = ome.getChannelName(0, c);
            Matcher view = channelName == null ? null : CHANNEL_VIEW.matcher(channelName);
            if (view != null && view.matches()) meta.put("Channel " + c + " view", Integer.valueOf(view.group(2)));
        }
        meta.put("Position folder", new File(position.dir).getAbsolutePath());
        meta.put("TIFF offset files", position.offsetsFolder);
        meta.put("Pyramid levels", String.join(", ", position.levels));
    }

    private static String annotationKey(String id) {
        return id != null && id.startsWith("Annotation:") ? id.substring("Annotation:".length()) : String.valueOf(id);
    }

    /**
     * A value of the companion's OME-XML, or {@code null} when an optional element on its path is
     * missing: OMEXMLMetadataImpl throws a NullPointerException there (for instance the annotation
     * counts of a companion file without StructuredAnnotations).
     */
    private static <T> T optional(Supplier<T> getter) {
        try {
            return getter.get();
        } catch (NullPointerException | IndexOutOfBoundsException e) {
            return null;
        }
    }

    private static int count(Supplier<Integer> getter) {
        Integer n = optional(getter);
        return n == null ? 0 : n;
    }
}
