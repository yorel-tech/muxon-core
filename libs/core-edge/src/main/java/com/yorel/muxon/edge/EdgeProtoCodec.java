/*
 * Copyright 2026 Yorel.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.yorel.muxon.edge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Hand-written protobuf codec for {@code edge_agent.proto}. Field numbers match that file so a
 * generated stub speaks the same bytes.
 */
public final class EdgeProtoCodec {

  public static final io.grpc.MethodDescriptor.Marshaller<byte[]> BYTES =
      new io.grpc.MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(byte[] value) {
          return new ByteArrayInputStream(value == null ? new byte[0] : value);
        }

        @Override
        public byte[] parse(InputStream stream) {
          try {
            return stream.readAllBytes();
          } catch (IOException e) {
            throw new EdgeAgentException(
                EdgeAgentException.Reason.INVALID, "unable to read edge RPC body");
          }
        }
      };

  private EdgeProtoCodec() {}

  public static byte[] healthResponse(String status) {
    return stringField(1, status);
  }

  public static byte[] validateRequest(String desiredJson) {
    return stringField(1, desiredJson);
  }

  public static byte[] validateResponse(boolean valid, String error) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeKey(out, 1, 0);
    writeVarint(out, valid ? 1 : 0);
    if (error != null && !error.isEmpty()) {
      writeString(out, 2, error);
    }
    return out.toByteArray();
  }

  public static byte[] applyRequest(String desiredJson) {
    return stringField(1, desiredJson);
  }

  public static byte[] applyResponse(String resultJson) {
    return stringField(1, resultJson);
  }

  public static byte[] observeRequest(String vpcId) {
    return stringField(1, vpcId);
  }

  public static byte[] observeResponse(long generation) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeKey(out, 1, 0);
    writeVarint(out, generation);
    return out.toByteArray();
  }

  public static byte[] rollbackRequest(String vpcId) {
    return stringField(1, vpcId);
  }

  public static byte[] rollbackResponse(String resultJson) {
    return stringField(1, resultJson);
  }

  public static byte[] observeTunnelsResponse(String tunnelsJson) {
    return stringField(1, tunnelsJson);
  }

  public static String readString(byte[] payload, int field) {
    Cursor cursor = new Cursor(payload);
    while (cursor.remaining()) {
      int key = cursor.readVarintInt();
      int number = key >>> 3;
      int wire = key & 0x7;
      if (wire == 2) {
        int length = cursor.readVarintInt();
        if (number == field) {
          return new String(cursor.data, cursor.index, length, StandardCharsets.UTF_8);
        }
        cursor.index += length;
      } else if (wire == 0) {
        cursor.readVarint();
      } else {
        break;
      }
    }
    return "";
  }

  public static long readVarint(byte[] payload, int field) {
    Cursor cursor = new Cursor(payload);
    while (cursor.remaining()) {
      int key = cursor.readVarintInt();
      int number = key >>> 3;
      int wire = key & 0x7;
      if (wire == 0) {
        long value = cursor.readVarint();
        if (number == field) {
          return value;
        }
      } else if (wire == 2) {
        cursor.index += cursor.readVarintInt();
      } else {
        break;
      }
    }
    return 0L;
  }

  private static final class Cursor {
    private final byte[] data;
    private int index;

    private Cursor(byte[] payload) {
      this.data = payload == null ? new byte[0] : payload;
    }

    private boolean remaining() {
      return index < data.length;
    }

    private int readVarintInt() {
      return (int) readVarint();
    }

    private long readVarint() {
      long value = 0;
      int shift = 0;
      while (index < data.length) {
        int bite = data[index++] & 0xFF;
        value |= (long) (bite & 0x7F) << shift;
        if ((bite & 0x80) == 0) {
          return value;
        }
        shift += 7;
      }
      return value;
    }
  }

  private static byte[] stringField(int field, String value) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeString(out, field, value == null ? "" : value);
    return out.toByteArray();
  }

  private static void writeString(ByteArrayOutputStream out, int field, String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    writeKey(out, field, 2);
    writeVarint(out, bytes.length);
    out.writeBytes(bytes);
  }

  private static void writeKey(ByteArrayOutputStream out, int field, int wire) {
    writeVarint(out, (field << 3) | wire);
  }

  private static void writeVarint(ByteArrayOutputStream out, long value) {
    long remaining = value;
    while ((remaining & ~0x7FL) != 0) {
      out.write((int) ((remaining & 0x7F) | 0x80));
      remaining >>>= 7;
    }
    out.write((int) remaining);
  }
}
