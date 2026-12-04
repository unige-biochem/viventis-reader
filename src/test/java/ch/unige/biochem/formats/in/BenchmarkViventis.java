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

import loci.common.DebugTools;
import loci.formats.IFormatReader;
import loci.formats.in.OMETiffReader;

import java.util.Arrays;

/**
 * Opens a real Viventis dataset with {@link ViventisReader} and, optionally, with Bio-Formats'
 * {@link OMETiffReader}, times opening and plane reads, and checks both give the same pixels.
 * <pre>
 * BenchmarkViventis &lt;companion.ome&gt; [--compare]
 * </pre>
 */
public class BenchmarkViventis {

    public static void main(String... args) throws Exception {
        DebugTools.setRootLevel("WARN");
        String id = args[0];
        boolean compare = args.length > 1 && args[1].equals("--compare");

        ViventisReader viventis = new ViventisReader();
        viventis.setFlattenedResolutions(false);
        long t0 = System.nanoTime();
        viventis.setId(id);
        System.out.printf("ViventisReader: setId %.2f s, %d series%n", seconds(t0), viventis.getSeriesCount());
        for (int s = 0; s < viventis.getSeriesCount(); s++) {
            viventis.setSeries(s);
            StringBuilder levels = new StringBuilder();
            for (int r = 0; r < viventis.getResolutionCount(); r++) {
                viventis.setResolution(r);
                levels.append(' ').append(viventis.getSizeX()).append('x').append(viventis.getSizeY());
            }
            viventis.setResolution(0);
            System.out.printf("  series %d: Z=%d C=%d T=%d, levels%s%n", s,
                    viventis.getSizeZ(), viventis.getSizeC(), viventis.getSizeT(), levels);
        }

        // Plane reads in the series of the opened position: first, middle and last timepoint, three Z each
        int opened = openedSeries(viventis, id);
        viventis.setSeries(opened);
        System.out.printf("Reading series %d (%s)%n", opened, viventis.getSeriesMetadataValue("Position folder"));
        int[][] zct = planesToRead(viventis);
        for (int r = 0; r < viventis.getResolutionCount(); r++) {
            viventis.setResolution(r);
            t0 = System.nanoTime();
            for (int[] p : zct) viventis.openBytes(viventis.getIndex(p[0], p[1], p[2]));
            System.out.printf("ViventisReader: level %d, %d planes in %.2f s%n", r, zct.length, seconds(t0));
        }
        viventis.setResolution(0);
        System.out.println("  offset sources: " + viventis.offsetSources().values().stream()
                .collect(java.util.stream.Collectors.groupingBy(o -> o, java.util.stream.Collectors.counting())));

        if (compare) {
            IFormatReader ome = new OMETiffReader();
            t0 = System.nanoTime();
            ome.setId(id);
            System.out.printf("OMETiffReader: setId %.2f s%n", seconds(t0));
            t0 = System.nanoTime();
            for (int[] p : zct) {
                int no = ome.getIndex(p[0], p[1], p[2]);
                byte[] expected = ome.openBytes(no);
                byte[] actual = viventis.openBytes(viventis.getIndex(p[0], p[1], p[2]));
                if (!Arrays.equals(expected, actual)) {
                    throw new AssertionError("Pixels differ at z=" + p[0] + " c=" + p[1] + " t=" + p[2]);
                }
            }
            System.out.printf("OMETiffReader: %d planes in %.2f s (including the ViventisReader reads), pixels identical%n",
                    zct.length, seconds(t0));
            ome.close();
        }
        viventis.close();
    }

    /** The series of the position folder holding {@code id}. */
    private static int openedSeries(ViventisReader reader, String id) {
        String dir = new java.io.File(id).getAbsoluteFile().getParentFile().getAbsolutePath();
        for (int s = 0; s < reader.getSeriesCount(); s++) {
            reader.setSeries(s);
            if (dir.equals(reader.getSeriesMetadataValue("Position folder"))) return s;
        }
        throw new IllegalStateException("No series for " + dir);
    }

    private static int[][] planesToRead(IFormatReader r) {
        int[] ts = {0, r.getSizeT() / 2, r.getSizeT() - 1};
        int[] zs = {0, r.getSizeZ() / 2, r.getSizeZ() - 1};
        int[][] planes = new int[ts.length * zs.length * r.getSizeC()][];
        int i = 0;
        for (int t : ts) for (int c = 0; c < r.getSizeC(); c++) for (int z : zs) planes[i++] = new int[]{z, c, t};
        return planes;
    }

    private static double seconds(long start) {
        return (System.nanoTime() - start) / 1e9;
    }
}
