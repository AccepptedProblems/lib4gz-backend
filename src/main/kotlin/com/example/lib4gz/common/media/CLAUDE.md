# media

Owns: proving an uploaded file is a clean photo, and the new JPEG written from its pixels.

## Rules

- Pure code. Imports only from `java.`, `javax.imageio.`, `kotlin.` and `org.slf4j.`: no
  Spring, no database, no storage, no other module.
- `PhotoCheck.clean` runs its checks in this order and stops at the first failure: name,
  size, first bytes and script markers on the raw upload; then the segment walk, which
  judges the frame and scans and builds a stripped copy; then, on the copy only, width and
  height from the header, the watched decode, and the new JPEG.
- The JDK reader never sees the uploaded bytes, only the stripped copy. Reading a header is
  not free in the JDK: it turns an embedded colour profile into a colour transform before
  any size is known, and a crafted profile held a check for 28.8 s inside `getWidth`.
- The copy keeps the start marker, a JFIF APP0 of the plain 16-byte length (no thumbnail),
  an Adobe APP14 of its fixed 14-byte length, DQT, DHT, DRI, the frame and everything from
  the first scan on. Every other APP segment and every COM is left out, so the picture is
  read as plain sRGB: a wide-gamut photo loses a little saturation.
- Storage only ever receives the bytes `PhotoCheck.clean` returned, never the uploaded file.
- `PhotoCheck` takes its limits (bytes, pixels a side, JPEG quality) as constructor
  parameters and holds none of its own. The decode deadline is one too, 2 seconds unless
  given.
- Only a baseline or extended sequential frame (`SOF0`, `SOF1`) is decoded, and only when
  the file holds no more scans than the frame has components. A progressive, lossless or
  arithmetic JPEG, or a sequential one with extra scans, is `UNREADABLE` before decoding:
  the JDK decoder redraws the whole picture after every scan, so such a file holds a
  photo-check thread for seconds and a progressive one takes up to 40 MB outside the heap.
  Scans are counted to the end of the file, so a file with data after its end marker may be
  refused.
- Before the first scan the walk accepts only the markers the decoder also reads with a
  length: APP0 to APP15, COM, DQT, DHT, DRI, `SOF0`, `SOF1` and fill bytes. The decoder
  reads a restart or TEM marker there with no length; a walk that read one would land
  somewhere else in the file than the decoder. Restart markers inside the scan data are
  normal (Apple's encoder writes them) and pass. The walk that judges the file is the one
  that builds the copy: there is no second parser.
- The decoder is watched as well, whatever the walk saw: it is told to stop after one pass
  more than the frame has components (`setSourceProgressivePasses`), and it is aborted, and
  the file is `UNREADABLE`, when it starts that pass or runs past the deadline. Without the
  pass cap, an aborted decode still runs through every remaining scan.
- Decoding and writing use only the JDK's own JPEG reader and writer, picked by class name.
  A codec a library registers with ImageIO is never used. No other format is ever decoded.
- The decoded picture becomes a fresh 3-channel JPEG with no metadata and no thumbnail.
  Grey pictures are copied sample for sample: `getRGB` would brighten them. Every other
  colour space (CMYK, YCCK) is `UNREADABLE`.
- Any warning from the reader is `UNREADABLE`: it papers over corrupt data with grey or
  garbage pixels.
- One 2,560 px check takes about 35 MB of heap. The upload runs checks two at a time, on a
  scheduler of its own (`photo-check`), never on the shared `boundedElastic` pool.
- No script marker shorter than 7 characters joins `SCRIPT_MARKERS`: shorter ones turn up by
  chance in honest photos. The scan stays a single pass over the raw bytes, with no regex and
  no copy of the file.
- `RefusedUpload.message` is the sentence for the person. Every content reason shares one
  sentence, so a sender never learns which check caught the file.
- The name rule is kept twice: `FileNameRule.kt` here and the web app's
  `../lib4gz-fe/src/app/shared/utils/attachment-limits.ts`. A change to one is a change to
  both, with the name table in each side's test.

## Verify

`./gradlew test --tests "com.example.lib4gz.common.media.*"`
