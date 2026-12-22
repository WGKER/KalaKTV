/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package androidx.media3.extractor.ts;

import static com.google.common.base.Preconditions.checkNotNull;

import android.util.SparseArray;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.ParsableBitArray;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.ts.TsPayloadReader.TrackIdGenerator;
import java.io.IOException;

/**
 * Extracts data from the MPEG-2 PS container format.
 *
 * <p>Modified copy of Media3 1.11.1 {@code PsExtractor} (Apache License 2.0). Changes:
 *
 * <ul>
 *   <li>Renamed to KtvPsExtractor; the video reader is {@link KtvH262Reader}.
 *   <li>A PES packet without PTS no longer gets timestamp 0. Video: {@link C#TIME_UNSET}, so that
 *       {@link KtvH262Reader} can derive the time from temporal_reference. Audio: the packet is
 *       treated as a continuation (the reader keeps adding the frame duration); only before the
 *       first PTS of that stream the original value 0 is passed (the audio readers throw on
 *       TIME_UNSET).
 *   <li>DVD private stream 1 (0xBD): each packet carries a 1-byte sub-stream id plus 3 more bytes
 *       (frame count, first access unit pointer) before the AC3 data. Sub-streams 0x80~0x87 get
 *       their own PesReader + Ac3Reader and their own track id ({@code (0xBD << 8) | sub}); the
 *       4-byte header is stripped. Other sub-streams (subtitles, DTS, LPCM...) are skipped. A
 *       payload that starts with an AC3 sync word (raw AC3, no sub-stream header) keeps the
 *       original single-track behaviour.
 *   <li>With {@code expectDvdPair}, tracks are only ended once two AC3 sub-streams were seen (or at
 *       {@link #DVD_PAIR_MAX_SEARCH_LENGTH}); otherwise a late second stream would be discarded.
 *   <li>One-shot diagnostics (tag DvdDiag) for sub-stream discovery and track finalisation.
 * </ul>
 *
 * <p>It lives in the {@code androidx.media3.extractor.ts} package on purpose: it needs the
 * package-private PsDurationReader / PsBinarySearchSeeker. Do not enable R8 repackaging for it.
 */
@UnstableApi
public final class KtvPsExtractor implements Extractor {

  /** Factory for {@link KtvPsExtractor} instances. */
  public static final ExtractorsFactory FACTORY = () -> new Extractor[] {new KtvPsExtractor()};

  /* package */ static final int PACK_START_CODE = 0x000001BA;
  /* package */ static final int SYSTEM_HEADER_START_CODE = 0x000001BB;
  /* package */ static final int PACKET_START_CODE_PREFIX = 0x000001;
  /* package */ static final int MPEG_PROGRAM_END_CODE = 0x000001B9;
  private static final int MAX_STREAM_ID_PLUS_ONE = 0x100;

  // Max search length for first audio and video track in input data.
  private static final long MAX_SEARCH_LENGTH = 1024 * 1024;
  // Max search length for additional audio and video tracks in input data after at least one audio
  // and video track has been found.
  private static final long MAX_SEARCH_LENGTH_AFTER_AUDIO_AND_VIDEO_FOUND = 8 * 1024;
  // DVD dual AC3: the caller has already seen both sub-streams within the first 2 MiB
  // (QuarkMediaSource.prime), so wait up to the same window for the second one.
  /* package */ static final long DVD_PAIR_MAX_SEARCH_LENGTH = 2 * 1024 * 1024;

  private static final String DIAG_TAG = "DvdDiag";
  private static final int DVD_AC3_FIRST = 0x80;
  private static final int DVD_AC3_LAST = 0x87;
  private static final int DVD_SUBSTREAM_HEADER_LENGTH = 4;
  private static final int PRIVATE_MODE_UNKNOWN = 0;
  private static final int PRIVATE_MODE_SUBSTREAM = 1;
  private static final int PRIVATE_MODE_RAW = 2;

  public static final int PRIVATE_STREAM_1 = 0xBD;
  public static final int AUDIO_STREAM = 0xC0;
  public static final int AUDIO_STREAM_MASK = 0xE0;
  public static final int VIDEO_STREAM = 0xE0;
  public static final int VIDEO_STREAM_MASK = 0xF0;

  private final TimestampAdjuster timestampAdjuster;
  private final SparseArray<PesReader> psPayloadReaders; // Indexed by pid
  private final ParsableByteArray psPacketBuffer;
  private final PsDurationReader durationReader;

  private boolean foundAllTracks;
  private boolean foundAudioTrack;
  private boolean foundVideoTrack;
  private long lastTrackPosition;

  private final boolean expectDvdPair;
  private int privateStreamMode;
  private int privatePayloadLength;
  private int dvdAc3Count;
  private final StringBuilder dvdAc3Found = new StringBuilder();
  private final boolean[] loggedIgnoredSubstream = new boolean[256];

  // Accessed only by the loading thread.
  @Nullable private PsBinarySearchSeeker psBinarySearchSeeker;
  private ExtractorOutput output;
  private boolean hasOutputSeekMap;

  public KtvPsExtractor() {
    this(new TimestampAdjuster(0), /* expectDvdPair= */ false);
  }

  /**
   * @param expectDvdPair Whether the file is known to carry two DVD AC3 sub-streams (0x80~0x87) in
   *     private stream 1. Tracks are then not ended before both are seen.
   */
  public KtvPsExtractor(boolean expectDvdPair) {
    this(new TimestampAdjuster(0), expectDvdPair);
  }

  public KtvPsExtractor(TimestampAdjuster timestampAdjuster) {
    this(timestampAdjuster, /* expectDvdPair= */ false);
  }

  public KtvPsExtractor(TimestampAdjuster timestampAdjuster, boolean expectDvdPair) {
    this.timestampAdjuster = timestampAdjuster;
    this.expectDvdPair = expectDvdPair;
    psPacketBuffer = new ParsableByteArray(4096);
    psPayloadReaders = new SparseArray<>();
    durationReader = new PsDurationReader();
  }

  // Extractor implementation.

  @Override
  public boolean sniff(ExtractorInput input) throws IOException {
    byte[] scratch = new byte[14];
    input.peekFully(scratch, 0, 14);

    // Verify the PACK_START_CODE for the first 4 bytes
    if (PACK_START_CODE
        != (((scratch[0] & 0xFF) << 24)
            | ((scratch[1] & 0xFF) << 16)
            | ((scratch[2] & 0xFF) << 8)
            | (scratch[3] & 0xFF))) {
      return false;
    }
    // Verify the 01xxx1xx marker on the 5th byte
    if ((scratch[4] & 0xC4) != 0x44) {
      return false;
    }
    // Verify the xxxxx1xx marker on the 7th byte
    if ((scratch[6] & 0x04) != 0x04) {
      return false;
    }
    // Verify the xxxxx1xx marker on the 9th byte
    if ((scratch[8] & 0x04) != 0x04) {
      return false;
    }
    // Verify the xxxxxxx1 marker on the 10th byte
    if ((scratch[9] & 0x01) != 0x01) {
      return false;
    }
    // Verify the xxxxxx11 marker on the 13th byte
    if ((scratch[12] & 0x03) != 0x03) {
      return false;
    }
    // Read the stuffing length from the 14th byte (last 3 bits)
    int packStuffingLength = scratch[13] & 0x07;
    input.advancePeekPosition(packStuffingLength);
    // Now check that the next 3 bytes are the beginning of an MPEG start code
    input.peekFully(scratch, 0, 3);
    return (PACKET_START_CODE_PREFIX
        == (((scratch[0] & 0xFF) << 16) | ((scratch[1] & 0xFF) << 8) | (scratch[2] & 0xFF)));
  }

  @Override
  public void init(ExtractorOutput output) {
    this.output = output;
  }

  @Override
  public void seek(long position, long timeUs) {
    // If the timestamp adjuster has not yet established a timestamp offset, we need to reset its
    // expected first sample timestamp to be the new seek position. Without this, the timestamp
    // adjuster would incorrectly establish its timestamp offset assuming that the first sample
    // after this seek corresponds to the start of the stream (or a previous seek position, if there
    // was one).
    boolean resetTimestampAdjuster = timestampAdjuster.getTimestampOffsetUs() == C.TIME_UNSET;
    if (!resetTimestampAdjuster) {
      long adjusterFirstSampleTimestampUs = timestampAdjuster.getFirstSampleTimestampUs();
      // Also reset the timestamp adjuster if its offset was calculated based on a non-zero position
      // in the stream (other than the position being seeked to), since in this case the offset may
      // not be accurate.
      resetTimestampAdjuster =
          adjusterFirstSampleTimestampUs != C.TIME_UNSET
              && adjusterFirstSampleTimestampUs != 0
              && adjusterFirstSampleTimestampUs != timeUs;
    }
    if (resetTimestampAdjuster) {
      timestampAdjuster.reset(timeUs);
    }

    if (psBinarySearchSeeker != null) {
      psBinarySearchSeeker.setSeekTargetUs(timeUs);
    }
    for (int i = 0; i < psPayloadReaders.size(); i++) {
      psPayloadReaders.valueAt(i).seek();
    }
  }

  @Override
  public void release() {
    // Do nothing
  }

  @Override
  public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
    // Asserts init has been called.
    checkNotNull(output);

    long inputLength = input.getLength();
    boolean canReadDuration = inputLength != C.LENGTH_UNSET;
    if (canReadDuration && !durationReader.isDurationReadFinished()) {
      return durationReader.readDuration(input, seekPosition);
    }
    maybeOutputSeekMap(inputLength);
    if (psBinarySearchSeeker != null && psBinarySearchSeeker.isSeeking()) {
      return psBinarySearchSeeker.handlePendingSeek(input, seekPosition);
    }

    input.resetPeekPosition();
    long peekBytesLeft =
        inputLength != C.LENGTH_UNSET ? inputLength - input.getPeekPosition() : C.LENGTH_UNSET;
    if (peekBytesLeft != C.LENGTH_UNSET && peekBytesLeft < 4) {
      onEndOfInput();
      return RESULT_END_OF_INPUT;
    }
    // First peek and check what type of start code is next.
    if (!input.peekFully(psPacketBuffer.getData(), 0, 4, true)) {
      onEndOfInput();
      return RESULT_END_OF_INPUT;
    }

    psPacketBuffer.setPosition(0);
    int nextStartCode = psPacketBuffer.readInt();
    if (nextStartCode == MPEG_PROGRAM_END_CODE) {
      onEndOfInput();
      return RESULT_END_OF_INPUT;
    } else if (nextStartCode == PACK_START_CODE) {
      // Now peek the rest of the pack_header.
      input.peekFully(psPacketBuffer.getData(), 0, 10);

      // We only care about the pack_stuffing_length in here, skip the first 77 bits.
      psPacketBuffer.setPosition(9);

      // Last 3 bits is the length.
      int packStuffingLength = psPacketBuffer.readUnsignedByte() & 0x07;

      // Now skip the stuffing and the pack header.
      input.skipFully(packStuffingLength + 14);
      return RESULT_CONTINUE;
    } else if (nextStartCode == SYSTEM_HEADER_START_CODE) {
      // We just skip all this, but we need to get the length first.
      input.peekFully(psPacketBuffer.getData(), 0, 2);

      // Length is the next 2 bytes.
      psPacketBuffer.setPosition(0);
      int systemHeaderLength = psPacketBuffer.readUnsignedShort();
      input.skipFully(systemHeaderLength + 6);
      return RESULT_CONTINUE;
    } else if (((nextStartCode & 0xFFFFFF00) >> 8) != PACKET_START_CODE_PREFIX) {
      input.skipFully(1); // Skip bytes until we see a valid start code again.
      return RESULT_CONTINUE;
    }

    // We're at the start of a regular PES packet now.
    // Get the stream ID off the last byte of the start code.
    int streamId = nextStartCode & 0xFF;
    long packetPosition = input.getPosition();

    // The next 2 bytes are the length. Once we have that we can consume the complete packet.
    input.peekFully(psPacketBuffer.getData(), 0, 2);
    psPacketBuffer.setPosition(0);
    int payloadLength = psPacketBuffer.readUnsignedShort();
    int pesLength = payloadLength + 6;

    int readerKey = streamId;
    int skipAfterHeader = 0;
    boolean packetRead = false;
    if (streamId == PRIVATE_STREAM_1) {
      // The sub-stream id follows the PES header, so the whole packet has to be read first.
      psPacketBuffer.reset(pesLength);
      input.readFully(psPacketBuffer.getData(), 0, pesLength);
      packetRead = true;
      readerKey = privateStreamReaderKey(psPacketBuffer.getData(), pesLength, packetPosition);
      if (readerKey != PRIVATE_STREAM_1) {
        skipAfterHeader = DVD_SUBSTREAM_HEADER_LENGTH;
      }
    }

    // Check to see if we have this one in our map yet, and if not, then add it.
    PesReader payloadReader = readerKey < 0 ? null : psPayloadReaders.get(readerKey);
    if (!foundAllTracks) {
      // A DVD sub-stream packet with nothing after its 4-byte header creates no reader: every queue
      // needs a format before preparation can finish, and only audio data can provide it.
      boolean emptySubstreamPacket =
          streamId == PRIVATE_STREAM_1
              && readerKey != PRIVATE_STREAM_1
              && privatePayloadLength <= DVD_SUBSTREAM_HEADER_LENGTH;
      if (payloadReader == null && readerKey >= 0 && !emptySubstreamPacket) {
        @Nullable ElementaryStreamReader elementaryStreamReader = null;
        if (streamId == PRIVATE_STREAM_1) {
          // Private stream, used for AC3 audio (one reader per DVD sub-stream, or one for raw AC3).
          elementaryStreamReader = new Ac3Reader(MimeTypes.VIDEO_PS);
          foundAudioTrack = true;
          lastTrackPosition = packetPosition;
          if (readerKey != PRIVATE_STREAM_1) {
            dvdAc3Count++;
            if (dvdAc3Found.length() > 0) {
              dvdAc3Found.append(',');
            }
            dvdAc3Found.append(Integer.toHexString(readerKey & 0xFF));
            diag("PS sub=0x" + Integer.toHexString(readerKey & 0xFF) + " first offset=" + packetPosition);
          } else {
            diag("PS raw AC3 in 0xBD first offset=" + packetPosition);
          }
        } else if ((streamId & AUDIO_STREAM_MASK) == AUDIO_STREAM) {
          elementaryStreamReader = new MpegAudioReader(MimeTypes.VIDEO_PS);
          foundAudioTrack = true;
          lastTrackPosition = packetPosition;
        } else if ((streamId & VIDEO_STREAM_MASK) == VIDEO_STREAM) {
          elementaryStreamReader = new KtvH262Reader(MimeTypes.VIDEO_PS);
          foundVideoTrack = true;
          lastTrackPosition = packetPosition;
        }
        if (elementaryStreamReader != null) {
          TrackIdGenerator idGenerator = new TrackIdGenerator(readerKey, MAX_STREAM_ID_PLUS_ONE);
          elementaryStreamReader.createTracks(output, idGenerator);
          payloadReader =
              new PesReader(
                  elementaryStreamReader,
                  timestampAdjuster,
                  (streamId & VIDEO_STREAM_MASK) == VIDEO_STREAM,
                  skipAfterHeader);
          psPayloadReaders.put(readerKey, payloadReader);
        }
      }
      boolean audioReady = expectDvdPair ? dvdAc3Count >= 2 : foundAudioTrack;
      long maxSearchPosition =
          audioReady && foundVideoTrack
              ? lastTrackPosition + MAX_SEARCH_LENGTH_AFTER_AUDIO_AND_VIDEO_FOUND
              : (expectDvdPair ? DVD_PAIR_MAX_SEARCH_LENGTH : MAX_SEARCH_LENGTH);
      if (packetPosition > maxSearchPosition) {
        finishTracks(packetPosition);
      }
    } else if (payloadReader == null
        && streamId == PRIVATE_STREAM_1
        && readerKey >= 0
        && readerKey != PRIVATE_STREAM_1) {
      logIgnoredSubstream(readerKey & 0xFF, packetPosition, "after endTracks");
    }

    if (!packetRead) {
      if (payloadReader == null) {
        // Just skip this data.
        input.skipFully(pesLength);
        return RESULT_CONTINUE;
      }
      psPacketBuffer.reset(pesLength);
      // Read the whole packet and the header for consumption.
      input.readFully(psPacketBuffer.getData(), 0, pesLength);
    }
    if (payloadReader != null) {
      psPacketBuffer.setPosition(6);
      payloadReader.consume(psPacketBuffer);
    }
    psPacketBuffer.setLimit(psPacketBuffer.capacity());

    return RESULT_CONTINUE;
  }

  // Internals.

  /**
   * Returns the reader key for a private stream 1 packet: {@code (0xBD << 8) | sub} for a DVD AC3
   * sub-stream, {@link #PRIVATE_STREAM_1} for raw AC3, or -1 if the packet is to be skipped.
   */
  private int privateStreamReaderKey(byte[] data, int pesLength, long packetPosition) {
    if (pesLength < 9) {
      return -1;
    }
    int payloadStart = 9 + (data[8] & 0xFF);
    if (payloadStart >= pesLength) {
      return -1;
    }
    privatePayloadLength = pesLength - payloadStart;
    int first = data[payloadStart] & 0xFF;
    // 双轨模式只认 0x80/0x81，与 DvdPairProbe 的探测口径一致：其它 AC3 子流不建轨，
    // 否则第三条子流会挤掉 0x81，或一条拿不到格式的孤立子流让准备阶段永远结束不了。
    boolean dvdAc3 =
        first >= DVD_AC3_FIRST && first <= (expectDvdPair ? DVD_AC3_FIRST + 1 : DVD_AC3_LAST);
    if (privateStreamMode == PRIVATE_MODE_UNKNOWN) {
      if (dvdAc3) {
        privateStreamMode = PRIVATE_MODE_SUBSTREAM;
      } else if (first == 0x0B
          && payloadStart + 1 < pesLength
          && (data[payloadStart + 1] & 0xFF) == 0x77) {
        privateStreamMode = PRIVATE_MODE_RAW;
      }
    }
    if (privateStreamMode == PRIVATE_MODE_RAW) {
      return PRIVATE_STREAM_1;
    }
    if (dvdAc3) {
      return (PRIVATE_STREAM_1 << 8) | first;
    }
    logIgnoredSubstream(first, packetPosition, "not DVD AC3");
    return -1;
  }

  private void finishTracks(long position) {
    if (foundAllTracks) {
      return;
    }
    foundAllTracks = true;
    output.endTracks();
    diag(
        "PS endTracks offset="
            + position
            + " dvdAc3=["
            + dvdAc3Found
            + "] video="
            + foundVideoTrack
            + " audio="
            + foundAudioTrack
            + " expectPair="
            + expectDvdPair);
  }

  private void logIgnoredSubstream(int sub, long position, String reason) {
    if (!loggedIgnoredSubstream[sub]) {
      loggedIgnoredSubstream[sub] = true;
      diag("PS ignore 0xBD sub=0x" + Integer.toHexString(sub) + " offset=" + position + " (" + reason + ")");
    }
  }

  private static void diag(String message) {
    try {
      android.util.Log.i(DIAG_TAG, message);
    } catch (Throwable ignored) {
      // Pure JVM tests: android.util.Log may be unavailable.
    }
  }

  /**
   * Returns the DVD sub-stream id (0x80~0x87) encoded in a format id created by this extractor, or
   * -1 if the format does not come from a DVD AC3 sub-stream. Tolerates prefixes such as {@code
   * "0:"} added by merging sources.
   */
  public static int dvdSubstreamOf(@Nullable String formatId) {
    if (formatId == null) {
      return -1;
    }
    int start = Math.max(formatId.lastIndexOf(':'), formatId.lastIndexOf('/')) + 1;
    int trackId;
    try {
      trackId = Integer.parseInt(formatId.substring(start));
    } catch (NumberFormatException e) {
      return -1;
    }
    int sub = trackId & 0xFF;
    return (trackId >> 8) == PRIVATE_STREAM_1 && sub >= DVD_AC3_FIRST && sub <= DVD_AC3_LAST
        ? sub
        : -1;
  }

  private void onEndOfInput() {
    // Short input: end tracks so that preparation can complete.
    finishTracks(-1);
    for (int i = 0; i < psPayloadReaders.size(); i++) {
      psPayloadReaders.valueAt(i).consumeEndOfInput();
    }
  }

  private void maybeOutputSeekMap(long inputLength) {
    if (!hasOutputSeekMap) {
      hasOutputSeekMap = true;
      if (durationReader.getDurationUs() != C.TIME_UNSET) {
        psBinarySearchSeeker =
            new PsBinarySearchSeeker(
                durationReader.getScrTimestampAdjuster(),
                durationReader.getDurationUs(),
                inputLength);
        output.seekMap(psBinarySearchSeeker.getSeekMap());
      } else {
        output.seekMap(new SeekMap.Unseekable(durationReader.getDurationUs()));
      }
    }
  }

  /** Parses PES packet data and extracts samples. */
  private static final class PesReader {

    // PES_header_data_length can be up to 255 (the upstream 64 would overflow on such packets).
    private static final int PES_SCRATCH_SIZE = 256;

    private final ElementaryStreamReader pesPayloadReader;
    private final TimestampAdjuster timestampAdjuster;
    private final ParsableBitArray pesScratch;

    private boolean ptsFlag;
    private boolean dtsFlag;
    private boolean seenFirstDts;
    private int extendedHeaderLength;
    private long timeUs;

    private final boolean isVideo;
    private final int skipAfterHeader;
    private boolean seenPts;

    public PesReader(
        ElementaryStreamReader pesPayloadReader,
        TimestampAdjuster timestampAdjuster,
        boolean isVideo,
        int skipAfterHeader) {
      this.isVideo = isVideo;
      this.skipAfterHeader = skipAfterHeader;
      this.pesPayloadReader = pesPayloadReader;
      this.timestampAdjuster = timestampAdjuster;
      pesScratch = new ParsableBitArray(new byte[PES_SCRATCH_SIZE]);
    }

    /**
     * Notifies the reader that a seek has occurred.
     *
     * <p>Following a call to this method, the data passed to the next invocation of {@link
     * #consume(ParsableByteArray)} will not be a continuation of the data that was previously
     * passed. Hence the reader should reset any internal state.
     */
    public void seek() {
      seenFirstDts = false;
      seenPts = false;
      pesPayloadReader.seek();
    }

    /**
     * Consumes the payload of a PS packet.
     *
     * @param data The PES packet. The position will be set to the start of the payload.
     * @throws ParserException If the payload could not be parsed.
     */
    public void consume(ParsableByteArray data) throws ParserException {
      data.readBytes(pesScratch.data, 0, 3);
      pesScratch.setPosition(0);
      parseHeader();
      data.readBytes(pesScratch.data, 0, extendedHeaderLength);
      pesScratch.setPosition(0);
      parseHeaderExtension();
      if (skipAfterHeader > 0) {
        // DVD sub-stream header (id, frame count, first access unit pointer): not audio data.
        if (data.bytesLeft() < skipAfterHeader) {
          return;
        }
        data.skipBytes(skipAfterHeader);
      }
      if (timeUs != C.TIME_UNSET || isVideo || !seenPts) {
        // Audio packet without PTS after the first PTS: skip packetStarted so the reader continues
        // from the previous frame time instead of being reset to 0.
        pesPayloadReader.packetStarted(
            timeUs == C.TIME_UNSET && !isVideo ? 0 : timeUs,
            TsPayloadReader.FLAG_DATA_ALIGNMENT_INDICATOR);
      }
      pesPayloadReader.consume(data);
      // We always have complete PES packets with program stream.
      pesPayloadReader.packetFinished();
    }

    private void consumeEndOfInput() {
      pesPayloadReader.endOfInputReached();
    }

    private void parseHeader() {
      // Note: see ISO/IEC 13818-1, section 2.4.3.6 for detailed information on the format of
      // the header.
      // First 8 bits are skipped: '10' (2), PES_scrambling_control (2), PES_priority (1),
      // data_alignment_indicator (1), copyright (1), original_or_copy (1)
      pesScratch.skipBits(8);
      ptsFlag = pesScratch.readBit();
      dtsFlag = pesScratch.readBit();
      // ESCR_flag (1), ES_rate_flag (1), DSM_trick_mode_flag (1),
      // additional_copy_info_flag (1), PES_CRC_flag (1), PES_extension_flag (1)
      pesScratch.skipBits(6);
      extendedHeaderLength = pesScratch.readBits(8);
    }

    private void parseHeaderExtension() {
      timeUs = C.TIME_UNSET;
      if (ptsFlag) {
        pesScratch.skipBits(4); // '0010' or '0011'
        long pts = (long) pesScratch.readBits(3) << 30;
        pesScratch.skipBits(1); // marker_bit
        pts |= pesScratch.readBits(15) << 15;
        pesScratch.skipBits(1); // marker_bit
        pts |= pesScratch.readBits(15);
        pesScratch.skipBits(1); // marker_bit
        if (!seenFirstDts && dtsFlag) {
          pesScratch.skipBits(4); // '0011'
          long dts = (long) pesScratch.readBits(3) << 30;
          pesScratch.skipBits(1); // marker_bit
          dts |= pesScratch.readBits(15) << 15;
          pesScratch.skipBits(1); // marker_bit
          dts |= pesScratch.readBits(15);
          pesScratch.skipBits(1); // marker_bit
          // Subsequent PES packets may have earlier presentation timestamps than this one, but they
          // should all be greater than or equal to this packet's decode timestamp. We feed the
          // decode timestamp to the adjuster here so that in the case that this is the first to be
          // fed, the adjuster will be able to compute an offset to apply such that the adjusted
          // presentation timestamps of all future packets are non-negative.
          timestampAdjuster.adjustTsTimestamp(dts);
          seenFirstDts = true;
        }
        timeUs = timestampAdjuster.adjustTsTimestamp(pts);
        seenPts = true;
      }
    }
  }
}
