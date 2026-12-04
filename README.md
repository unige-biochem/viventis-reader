# Leica Viventis Reader

[![build](https://github.com/unige-biochem/viventis-reader/actions/workflows/build-main.yml/badge.svg)](https://github.com/unige-biochem/viventis-reader/actions/workflows/build-main.yml)
[![Maven SciJava](https://img.shields.io/maven-metadata/v?metadataUrl=https%3A%2F%2Fmaven.scijava.org%2Fcontent%2Frepositories%2Freleases%2Fch%2Funige%2Fbiochem%2Fviventis-reader%2Fmaven-metadata.xml&label=maven.scijava.org)](https://maven.scijava.org/#browse/browse:releases:ch%2Funige%2Fbiochem%2Fviventis-reader)

A [Bio-Formats](https://github.com/ome/bioformats) reader for datasets written by the Leica
Viventis software (light-sheet acquisition and post-processing, "OME-TIFF stacks" format). It
opens in seconds what the Bio-Formats OME-TIFF reader opens in minutes, and it exposes the
pyramids the Viventis software writes.

## Why

A Viventis dataset is a standard binary-only OME-TIFF set, one folder per position:

```
<acquisition>/
  Position 1_Settings 1/
    ome-tiff.companion.ome           OME-XML of the position
    t0001_488_View1.tif ...          one BigTIFF stack per timepoint and channel
  Position 1_Settings 1_Optional/    (optional)
    TiffOffsets/t0001_488_View1.json                IFD offsets of each stack
    Pyramids/t0001_488_View1_bin02.tif, _bin04 ...  downsampled stacks
    Pyramids/TiffOffsets/t0001_488_View1_bin02.json
  Position 2_Settings 1/ ...
```

The Viventis software writes each plane's IFD *after* the plane's pixels. To find plane `k`, a
TIFF reader follows the IFD chain from the start of the file, one seek per plane. On a network
share that is about 2 s per 248-plane file, and the OME-TIFF reader does it for every file of the
dataset. This reader:

- reads only the companion files when a dataset is opened;
- finds a plane's IFD directly, from the `TiffOffsets` JSON when there is one, otherwise by
  prediction (in an uncompressed stack, IFDs after the first are evenly spaced), and checks
  each predicted IFD before using it. If the prediction does not check out, or the stack is
  compressed, it walks the IFD chain of that file once;
- exposes the `Pyramids` folder as resolution levels.

## What you get

| Bio-Formats | Viventis |
|---|---|
| series | position folder of the acquisition (all of them, whichever file is opened) |
| resolution levels | the `Pyramids` folder (`bin02`, `bin04`, ...) |
| channels | as listed by the companion file: in a raw acquisition, each view is a channel (`488_View1`, `488_View2`, ...) |
| channel `Fluor` | in a raw acquisition, the channel name without `_ViewN` (`488`, `561`, `Transmitetd`, sic) |
| channel `ExcitationWavelength` | in a raw acquisition, that prefix in nm when it is a number (`488_View1`: 488 nm) |
| Z, T | as listed by the companion file |
| series metadata | the Viventis annotations (`DarkOffset`, `ShadingCorrectionFactors`, ...) and, in a raw acquisition, the view of each channel: `Channel 0 view` = 1, `Channel 1 view` = 2, ... (channel index from 0) |

The Viventis companion files give neither fluorophore nor wavelength: the values above are
derived from the channel name, and a value the companion file gives would be used instead.
Processed data has no `_ViewN` channels: nothing is derived there.

Planes whose file is missing (interrupted acquisition) are read as zeros. Without the
`_Optional` folder everything works, with predicted offsets and no pyramid.

Compressed stacks are read too. The Viventis software offers lossless Zstandard compression
since version 3.1, and Bio-Formats decodes it (TIFF compression 50000). Keep the `TiffOffsets`
folder with compressed data: compressed planes differ in size, so offsets cannot be predicted
and, without the JSON, the reader walks each file's IFD chain. This is tested on synthetic
Zstandard and Deflate stacks only: no Viventis dataset written with compression has been
checked yet.

### Speed

Network share, measured on 2026-12-04:

| Dataset | Open | First plane reads |
|---|---|---|
| processed, 8 positions, 248 Z x 2 C x 96 T, 1018 x 1016 | 2.1 s | 18 planes in 1.7 s |
| raw, 10 positions, 150 Z x 6 C x 127 T, 2280 x 2241, 4 levels | 5.9 s | 54 planes in 10 s (full res), 2 s (bin08) |

Against the Bio-Formats OME-TIFF reader, on one position of the processed dataset not read
before (`BenchmarkViventis --compare`), with identical pixels:

| | This reader | OME-TIFF reader |
|---|---|---|
| Open | 1.1 s (all 8 positions) | 83 s (one position) |
| First 18 full-resolution plane reads, 3 timepoints | 1.3 s | about 15 s |

## Installation

*Not on an update site yet.* Build and copy the jar into `Fiji.app/jars`:

```bash
mvn clean install
cp target/viventis-reader-*.jar /path/to/Fiji.app/jars/
```

In Fiji, `ViventisReaderService` registers the reader when Fiji starts: `File > Import >
Bio-Formats` and every tool that builds a default Bio-Formats `ImageReader` (BigDataViewer
openers, ...) then use it for Viventis datasets.

Outside Fiji, register it once, or use it directly:

```java
ViventisReader.register();                 // new ImageReader() now picks it for Viventis datasets

ViventisReader reader = new ViventisReader();
reader.setFlattenedResolutions(false);
reader.setId(".../Position 1_Settings 1/ome-tiff.companion.ome");
```

Bio-Formats itself only knows the readers listed in its `readers.txt`. Listing this one there
(as was done for the Zeiss quick-start CZI reader) is the way to make it available everywhere
without `register()`.

### Options

Set through `DynamicMetadataOptions`:

| Key | Default | |
|---|---|---|
| `viventis.group_positions` | `true` | all position folders as series; `false`: only the opened one |
| `viventis.use_offset_files` | `true` | use the `TiffOffsets` JSON; `false`: predict |
| `viventis.use_pyramids` | `true` | expose the `Pyramids` folder as resolution levels |

## Not done yet

- **Views as angles.** Views stay channels, as in the companion file, and the reader gives the
  view of each channel in standard metadata (see above). Tools such as
  bigdataviewer-image-loaders still have to turn it into a BigStitcher `Angle`: for format
  "Leica Viventis", the angle of a channel is its `_ViewN` (or the `Channel <c> view` series
  metadata), and its `Fluor` is the BigStitcher channel. They need no dependency on this reader.
- The `MaxZ` projections and `AlignmentResults` of the `_Optional` folder are not exposed.
- Stage positions of the `Settings/STAGE_PositionSettings.json` file are not read (the companion
  file has plane positions).
- Reading a sub-region reads through Bio-Formats' `TiffParser`, which is not tuned for strips of
  a full plane.

## Development

Requires JDK 21 and Maven. Inherits from [pom-scijava](https://github.com/scijava/pom-scijava)
45.1.0 (Bio-Formats 8.5.0).

```bash
mvn clean install     # build + tests on a synthetic Viventis dataset
```

In the test sources:

- `BenchmarkViventis <companion.ome> [--compare]` times a real dataset, and with `--compare`
  checks the pixels against the OME-TIFF reader;
- `SimpleIJLaunch` starts Fiji with the reader registered.

Releases are cut with [`release-version.sh`](https://github.com/scijava/scijava-scripts) from
scijava-scripts.

## License

MIT License, see [LICENSE.txt](LICENSE.txt).
