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

import android.util.Pair;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.container.NalUnitUtil;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.TsPayloadReader.TrackIdGenerator;
import java.util.Arrays;
import java.util.Collections;

/**
 * Parses a continuous H262 byte stream and extracts individual frames.
 *
 * <p>Modified copy of Media3 1.11.1 {@code H262Reader} (Apache License 2.0). Changes:
 *
 * <ul>
 *   <li>Renamed; the UserData (closed caption) support was removed.
 *   <li>Sample timestamps are derived in display order from the 10-bit temporal_reference of each
 *       picture header. A picture whose PES carries a PTS uses it and becomes the anchor of its GOP;
 *       the other pictures get {@code anchorPts + (tr - anchorTr) * frameDuration}. When a GOP has
 *       no anchor yet, the time is extrapolated from the end of the previous GOP. Without any
 *       earlier timing the sample is dropped, as in the original.
 *   <li>The sample time is resolved when the sample is output (the picture header may be split over
 *       PES packets).
 * </ul>
 */
@UnstableApi
public final class KtvH262Reader implements ElementaryStreamReader {

  private static final int START_PICTURE = 0x00;
  private static final int START_SEQUENCE_HEADER = 0xB3;
  private static final int START_EXTENSION = 0xB5;
  private static final int START_GROUP = 0xB8;
  private static final int START_USER_DATA = 0xB2;

  private String formatId;
  private TrackOutput output;

  // Maps (frame_rate_code - 1) indices to values, as defined in ITU-T H.262 Table 6-4.
  private static final double[] FRAME_RATE_VALUES =
      new double[] {24000d / 1001, 24, 25, 30000d / 1001, 30, 50, 60000d / 1001, 60};

  private final String containerMimeType;

  // State that should be reset on seek.
  private final boolean[] prefixFlags;
  private final CsdBuffer csdBuffer;
  private long totalBytesWritten;
  private boolean startedFirstSample;

  // State that should not be reset on seek.
  private boolean hasOutputFormat;

  // Per packet state that gets reset at the start of each packet.
  private long pesTimeUs;

  // Display-order timing state (reset on seek).
  private double frameDurationExactUs;
  private int gopCounter;
  private boolean pendingNewGop;
  private boolean hasAnchor;
  private int anchorGop;
  private int anchorTr;
  private long anchorPtsUs;
  private boolean hasPrevGop;
  private boolean hasResolvedGop;
  private int resolvedGop;
  private long gopMaxTimeUs = C.TIME_UNSET; // Max time assigned so far inside the current GOP.
  private long prevGopEndUs; // End (max time + one frame) of the GOP before the current one.
  private int headerBytesNeeded; // Picture header bytes still to read into headerBytes.
  private final byte[] headerBytes = new byte[2];

  // Per sample state that gets reset at the start of each sample.
  private long samplePosition;
  /** PTS of the PES packet in which the current sample started, or TIME_UNSET. */
  private long samplePesTimeUs;
  /** temporal_reference of the current sample's picture, or -1 while not yet parsed. */
  private int sampleTr;
  /** GOP counter value of the current sample's picture. */
  private int sampleGop;
  private boolean sampleIsKeyframe;
  private boolean sampleHasPicture;

  public KtvH262Reader(String containerMimeType) {
    this.containerMimeType = containerMimeType;
    prefixFlags = new boolean[4];
    csdBuffer = new CsdBuffer(128);
    pesTimeUs = C.TIME_UNSET;
    resetSampleState();
  }

  @Override
  public void seek() {
    NalUnitUtil.clearPrefixFlags(prefixFlags);
    csdBuffer.reset();
    totalBytesWritten = 0;
    startedFirstSample = false;
    sampleHasPicture = false;
    pesTimeUs = C.TIME_UNSET;
    resetSampleState();
    // Timing anchors are meaningless after a discontinuity.
    hasAnchor = false;
    hasPrevGop = false;
    hasResolvedGop = false;
    gopMaxTimeUs = C.TIME_UNSET;
    pendingNewGop = false;
    headerBytesNeeded = 0;
  }

  private void resetSampleState() {
    samplePesTimeUs = C.TIME_UNSET;
    sampleTr = -1;
    sampleGop = 0;
  }

  @Override
  public void createTracks(ExtractorOutput extractorOutput, TrackIdGenerator idGenerator) {
    idGenerator.generateNewId();
    formatId = idGenerator.getFormatId();
    output = extractorOutput.track(idGenerator.getTrackId(), C.TRACK_TYPE_VIDEO);
  }

  @Override
  public void packetStarted(long pesTimeUs, @TsPayloadReader.Flags int flags) {
    // TODO (Internal b/32267012): Consider using random access indicator.
    this.pesTimeUs = pesTimeUs;
  }

  @Override
  public void consume(ParsableByteArray data) {
    // Asserts that createTracks has been called.
    checkNotNull(output);
    int offset = data.getPosition();
    int limit = data.limit();
    byte[] dataArray = data.getData();

    // Finish a picture header that was split over two PES packets.
    if (headerBytesNeeded > 0 && limit > offset) {
      int n = Math.min(headerBytesNeeded, limit - offset);
      for (int i = 0; i < n; i++) {
        headerBytes[2 - headerBytesNeeded + i] = dataArray[offset + i];
      }
      headerBytesNeeded -= n;
      if (headerBytesNeeded == 0) {
        sampleTr = parseTemporalReference();
      }
    }

    // Append the data to the buffer.
    totalBytesWritten += data.bytesLeft();
    output.sampleData(data, data.bytesLeft());

    while (true) {
      int startCodeOffset = NalUnitUtil.findNalUnit(dataArray, offset, limit, prefixFlags);

      if (startCodeOffset == limit) {
        // We've scanned to the end of the data without finding another start code.
        if (!hasOutputFormat) {
          csdBuffer.onData(dataArray, offset, limit);
        }
        return;
      }

      // We've found a start code with the following value.
      int startCodeValue = data.getData()[startCodeOffset + 3] & 0xFF;
      // This is the number of bytes from the current offset to the start of the next start
      // code. It may be negative if the start code started in the previously consumed data.
      int lengthToStartCode = startCodeOffset - offset;

      if (!hasOutputFormat) {
        if (lengthToStartCode > 0) {
          csdBuffer.onData(dataArray, offset, startCodeOffset);
        }
        // This is the number of bytes belonging to the next start code that have already been
        // passed to csdBuffer.
        int bytesAlreadyPassed = lengthToStartCode < 0 ? -lengthToStartCode : 0;
        if (csdBuffer.onStartCode(startCodeValue, bytesAlreadyPassed)) {
          // The csd data is complete, so we can decode and output the media format.
          Pair<Format, Double> result =
              parseCsdBuffer(csdBuffer, checkNotNull(formatId), containerMimeType);
          output.format(result.first);
          frameDurationExactUs = result.second;
          hasOutputFormat = true;
        }
      }
      if (startCodeValue == START_PICTURE || startCodeValue == START_SEQUENCE_HEADER) {
        int bytesWrittenPastStartCode = limit - startCodeOffset;
        if (sampleHasPicture && hasOutputFormat) {
          long sampleTimeUs = resolveSampleTimeUs();
          if (sampleTimeUs != C.TIME_UNSET) {
            // Output the sample.
            @C.BufferFlags int flags = sampleIsKeyframe ? C.BUFFER_FLAG_KEY_FRAME : 0;
            int size = (int) (totalBytesWritten - samplePosition) - bytesWrittenPastStartCode;
            output.sampleMetadata(sampleTimeUs, flags, size, bytesWrittenPastStartCode, null);
          }
        }
        if (!startedFirstSample || sampleHasPicture) {
          // Start the next sample.
          samplePosition = totalBytesWritten - bytesWrittenPastStartCode;
          // The PES PTS belongs to the first access unit starting in that PES packet, so it is
          // consumed here exactly once. The final time is resolved when the sample is output.
          samplePesTimeUs = pesTimeUs;
          sampleTr = -1;
          sampleIsKeyframe = false;
          pesTimeUs = C.TIME_UNSET;
          startedFirstSample = true;
        }
        sampleHasPicture = startCodeValue == START_PICTURE;
        if (sampleHasPicture) {
          if (pendingNewGop) {
            gopCounter++;
            pendingNewGop = false;
          }
          sampleGop = gopCounter;
          // picture_header: temporal_reference(10) picture_coding_type(3) ... follows the start code.
          int available = Math.max(0, Math.min(2, limit - (startCodeOffset + 4)));
          for (int i = 0; i < available; i++) {
            headerBytes[i] = dataArray[startCodeOffset + 4 + i];
          }
          headerBytesNeeded = 2 - available;
          if (headerBytesNeeded == 0) {
            sampleTr = parseTemporalReference();
          }
        }
      } else if (startCodeValue == START_GROUP) {
        sampleIsKeyframe = true;
        // temporal_reference restarts at every GOP header.
        pendingNewGop = true;
      }

      offset = startCodeOffset + 3;
    }
  }

  @Override
  public void endOfInputReached() {
    // Asserts that createTracks has been called.
    checkNotNull(output);
    if (startedFirstSample && hasOutputFormat) {
      long sampleTimeUs = resolveSampleTimeUs();
      if (sampleTimeUs != C.TIME_UNSET) {
        @C.BufferFlags int flags = sampleIsKeyframe ? C.BUFFER_FLAG_KEY_FRAME : 0;
        int size = (int) (totalBytesWritten - samplePosition);
        output.sampleMetadata(sampleTimeUs, flags, size, /* offset= */ 0, /* cryptoData= */ null);
      }
    }
  }

  private int parseTemporalReference() {
    return ((headerBytes[0] & 0xFF) << 2) | ((headerBytes[1] & 0xFF) >> 6);
  }

  private long frameOffsetUs(int frames) {
    return Math.round(frames * frameDurationExactUs);
  }

  /**
   * Returns the presentation time of the sample that is being completed, or {@link C#TIME_UNSET}
   * if it cannot be determined (it is then dropped, as in the original reader). Must be called
   * once per sample in decode order; it consumes the sample's state.
   */
  private long resolveSampleTimeUs() {
    if (sampleTr < 0) {
      return C.TIME_UNSET;
    }
    int tr = sampleTr;
    int gop = sampleGop;
    long pes = samplePesTimeUs;
    sampleTr = -1;
    samplePesTimeUs = C.TIME_UNSET;

    if (!hasResolvedGop || gop != resolvedGop) {
      if (hasResolvedGop && gopMaxTimeUs != C.TIME_UNSET) {
        prevGopEndUs = gopMaxTimeUs + frameOffsetUs(1);
        hasPrevGop = true;
      }
      resolvedGop = gop;
      hasResolvedGop = true;
      gopMaxTimeUs = C.TIME_UNSET;
    }

    long timeUs;
    if (pes != C.TIME_UNSET) {
      timeUs = pes;
    } else if (hasAnchor && anchorGop == gop) {
      // temporal_reference is 10 bits; use the signed modular difference.
      int delta = ((tr - anchorTr + 512) & 1023) - 512;
      timeUs = anchorPtsUs + frameOffsetUs(delta);
    } else if (hasPrevGop) {
      // New GOP whose first picture has no PTS: continue right after the previous GOP.
      timeUs = prevGopEndUs + frameOffsetUs(tr);
    } else {
      return C.TIME_UNSET;
    }
    if (pes != C.TIME_UNSET || !(hasAnchor && anchorGop == gop)) {
      hasAnchor = true;
      anchorGop = gop;
      anchorTr = tr;
      anchorPtsUs = timeUs;
    }
    if (gopMaxTimeUs == C.TIME_UNSET || timeUs > gopMaxTimeUs) {
      gopMaxTimeUs = timeUs;
    }
    return timeUs;
  }

  /**
   * Parses the {@link Format} and frame duration from a csd buffer.
   *
   * @param csdBuffer The csd buffer.
   * @param formatId The id for the generated format.
   * @param containerMimeType The MIME type of the container for the generated format.
   * @return A pair consisting of the {@link Format} and the exact (not truncated) frame duration in microseconds, or 0 if
   *     the duration could not be determined.
   */
  private static Pair<Format, Double> parseCsdBuffer(
      CsdBuffer csdBuffer, String formatId, String containerMimeType) {
    byte[] csdData = Arrays.copyOf(csdBuffer.data, csdBuffer.length);

    int firstByte = csdData[4] & 0xFF;
    int secondByte = csdData[5] & 0xFF;
    int thirdByte = csdData[6] & 0xFF;
    int width = (firstByte << 4) | (secondByte >> 4);
    int height = (secondByte & 0x0F) << 8 | thirdByte;

    float pixelWidthHeightRatio = 1f;
    int aspectRatioCode = (csdData[7] & 0xF0) >> 4;
    switch (aspectRatioCode) {
      case 2:
        pixelWidthHeightRatio = (4 * height) / (float) (3 * width);
        break;
      case 3:
        pixelWidthHeightRatio = (16 * height) / (float) (9 * width);
        break;
      case 4:
        pixelWidthHeightRatio = (121 * height) / (float) (100 * width);
        break;
      default:
        // Do nothing.
        break;
    }

    Format format =
        new Format.Builder()
            .setId(formatId)
            .setContainerMimeType(containerMimeType)
            .setSampleMimeType(MimeTypes.VIDEO_MPEG2)
            .setWidth(width)
            .setHeight(height)
            .setPixelWidthHeightRatio(pixelWidthHeightRatio)
            .setInitializationData(Collections.singletonList(csdData))
            .build();

    double frameDurationUs = 0;
    int frameRateCodeMinusOne = (csdData[7] & 0x0F) - 1;
    if (0 <= frameRateCodeMinusOne && frameRateCodeMinusOne < FRAME_RATE_VALUES.length) {
      double frameRate = FRAME_RATE_VALUES[frameRateCodeMinusOne];
      int sequenceExtensionPosition = csdBuffer.sequenceExtensionPosition;
      int frameRateExtensionN = (csdData[sequenceExtensionPosition + 9] & 0x60) >> 5;
      int frameRateExtensionD = (csdData[sequenceExtensionPosition + 9] & 0x1F);
      if (frameRateExtensionN != frameRateExtensionD) {
        frameRate *= (frameRateExtensionN + 1d) / (frameRateExtensionD + 1);
      }
      frameDurationUs = C.MICROS_PER_SECOND / frameRate;
    }

    return Pair.create(format, frameDurationUs);
  }

  private static final class CsdBuffer {

    private static final byte[] START_CODE = new byte[] {0, 0, 1};

    private boolean isFilling;

    public int length;
    public int sequenceExtensionPosition;
    public byte[] data;

    public CsdBuffer(int initialCapacity) {
      data = new byte[initialCapacity];
    }

    /** Resets the buffer, clearing any data that it holds. */
    public void reset() {
      isFilling = false;
      length = 0;
      sequenceExtensionPosition = 0;
    }

    /**
     * Called when a start code is encountered in the stream.
     *
     * @param startCodeValue The start code value.
     * @param bytesAlreadyPassed The number of bytes of the start code that have been passed to
     *     {@link #onData(byte[], int, int)}, or 0.
     * @return Whether the csd data is now complete. If true is returned, neither this method nor
     *     {@link #onData(byte[], int, int)} should be called again without an interleaving call to
     *     {@link #reset()}.
     */
    public boolean onStartCode(int startCodeValue, int bytesAlreadyPassed) {
      if (isFilling) {
        length -= bytesAlreadyPassed;
        if (sequenceExtensionPosition == 0 && startCodeValue == START_EXTENSION) {
          sequenceExtensionPosition = length;
        } else {
          isFilling = false;
          return true;
        }
      } else if (startCodeValue == START_SEQUENCE_HEADER) {
        isFilling = true;
      }
      onData(START_CODE, 0, START_CODE.length);
      return false;
    }

    /**
     * Called to pass stream data.
     *
     * @param newData Holds the data being passed.
     * @param offset The offset of the data in {@code data}.
     * @param limit The limit (exclusive) of the data in {@code data}.
     */
    public void onData(byte[] newData, int offset, int limit) {
      if (!isFilling) {
        return;
      }
      int readLength = limit - offset;
      if (data.length < length + readLength) {
        data = Arrays.copyOf(data, (length + readLength) * 2);
      }
      System.arraycopy(newData, offset, data, length, readLength);
      length += readLength;
    }
  }
}
