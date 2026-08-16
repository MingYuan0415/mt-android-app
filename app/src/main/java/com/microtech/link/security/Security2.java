// Copyright 2022 Espressif Systems (Shanghai) PTE LTD
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
//
// Modified by MicroTech for Device Link: raw byte credentials, explicit
// close() with best-effort mutable-buffer zeroization, and fail-fast cipher
// initialization.

package com.microtech.link.security;


import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.microtech.link.security.proto.S2SessionCmd0;
import com.microtech.link.security.proto.S2SessionCmd1;
import com.microtech.link.security.proto.S2SessionResp0;
import com.microtech.link.security.proto.S2SessionResp1;
import com.microtech.link.security.proto.Sec2MsgType;
import com.microtech.link.security.proto.Sec2Payload;
import com.microtech.link.security.proto.SecSchemeVersion;
import com.microtech.link.security.proto.SessionData;
import com.microtech.link.security.proto.Status;
import com.microtech.link.security.srp6a.BigIntegerUtils;
import com.microtech.link.security.srp6a.SRP6ClientCredentials;
import com.microtech.link.security.srp6a.SRP6ClientSession;
import com.microtech.link.security.srp6a.SRP6CryptoParams;
import com.microtech.link.security.srp6a.SRP6Exception;

import java.math.BigInteger;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Protocomm Security 2 client session with raw byte credentials.
 *
 * <p>The SRP password is consumed as raw bytes (never converted to a
 * {@link String}) so random 16-byte POPs and long-term application
 * credentials round-trip losslessly. The session owns all key material;
 * call {@link #close()} after the session is abandoned or torn down.
 */
public final class Security2 implements Security {
    
    private static final int SESSION_STATE_REQUEST1 = 0;
    private static final int SESSION_STATE_RESPONSE1_REQUEST2 = 1;
    private static final int SESSION_STATE_RESPONSE2 = 2;
    private static final int SESSION_STATE_FINISHED = 3;

    private static final int PUBLIC_KEY_BYTES = 384;
    private static final int DIGEST_BYTES = 64;
    private static final int SALT_BYTES = 16;
    /**
     * Single source of truth for the AES-256 session key size: the frozen
     * `SecurityRequirements.encryption_key_bytes` value (docs/core/v2/security.md).
     */
    public static final int AES_KEY_BYTES = com.microtech.link.LinkConstants.SECURITY_ENCRYPTION_KEY_BYTES;

    private int sessionState = SESSION_STATE_REQUEST1;

    private byte[] userName;

    private Cipher cipher;
    private SRP6ClientSession client;

    private BigInteger clientPublicKey = null;
    private BigInteger devicePublicKey = null;
    private byte[] deviceNonce;
    private byte[] clientProof;
    private byte[] sharedKey;
    private byte[] key;
    private long counter;
    private boolean closed;
    private int secPatchVersion = 0;

    /**
     * Creates a Security 2 client session.
     *
     * @param username     SRP identity bytes, e.g. ASCII "microtech".
     * @param password     SRP password bytes (raw POP or long-term
     *                     application credential).
     * @param patchVersion Protocomm Security 2 patch version (1 selects the
     *                     12-byte IV with counter nonce).
     */
    public Security2(final byte[] username, final byte[] password, final int patchVersion) {

        if (username == null || username.length == 0)
            throw new IllegalArgumentException("The SRP username must not be null or empty");

        if (password == null)
            throw new IllegalArgumentException("The SRP password must not be null");

        userName = username.clone();
        this.secPatchVersion = patchVersion;
        try {
            cipher = Cipher.getInstance("AES/GCM/NoPadding");
            client = new SRP6ClientSession();
            client.step1(userName, password);
        } catch (NoSuchAlgorithmException | NoSuchPaddingException e) {
            close();
            throw new IllegalStateException("AES-GCM is unavailable", e);
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    @Override
    public synchronized byte[] getNextRequestInSession(final byte[] hexData) {
        ensureOpen();
        try {
            byte[] request = null;
            switch (this.sessionState) {
                case SESSION_STATE_REQUEST1:
                    this.sessionState = SESSION_STATE_RESPONSE1_REQUEST2;
                    request = this.getStep0Request();
                    break;
                case SESSION_STATE_RESPONSE1_REQUEST2:
                    this.sessionState = SESSION_STATE_RESPONSE2;
                    this.processStep0Response(hexData);
                    request = this.getStep1Request();
                    break;
                case SESSION_STATE_RESPONSE2:
                    this.sessionState = SESSION_STATE_FINISHED;
                    this.processStep1Response(hexData);
                    break;
                default:
                    break;
            }
            return request;
        } catch (RuntimeException error) {
            close();
            throw error;
        }
    }

    private byte[] getStep0Request() {
        try {
            try {
                clientPublicKey = client.getClientPublicKey(
                    SRP6CryptoParams.getInstance(3072, "SHA-512"));
            } catch (SRP6Exception e) {
                throw new Security2Exception(
                    Security2Exception.Kind.SESSION,
                    "SRP client key generation failed",
                    e
                );
            }
            final byte[] publicKeyA = BigIntegerUtils.unsignedFixed(clientPublicKey,
                    PUBLIC_KEY_BYTES);

            final S2SessionCmd0 sessionCmd0 = S2SessionCmd0
                .newBuilder()
                .setClientUsername(ByteString.copyFrom(userName))
                .setClientPubkey(ByteString.copyFrom(publicKeyA))
                .build();
            final Sec2Payload sec2Payload = Sec2Payload
                .newBuilder()
                .setSc0(sessionCmd0)
                .build();
            final SessionData sessionData = SessionData
                .newBuilder()
                .setSecVer(SecSchemeVersion.SecScheme2)
                .setSec2(sec2Payload)
                .build();
            return sessionData.toByteArray();
        } catch (Security2Exception e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Security 2 step-0 request failed", e);
        }
    }

    private byte[] getStep1Request() {
        final S2SessionCmd1 sessionCmd1 = S2SessionCmd1
            .newBuilder()
            .setClientProof(ByteString.copyFrom(clientProof))
            .build();
        final Sec2Payload sec2Payload = Sec2Payload
            .newBuilder()
            .setSc1(sessionCmd1)
            .setMsg(Sec2MsgType.S2Session_Command1)
            .build();
        final SessionData sessionData = SessionData
            .newBuilder()
            .setSecVer(SecSchemeVersion.SecScheme2)
            .setSec2(sec2Payload)
            .build();
        return sessionData.toByteArray();
    }

    private void processStep0Response(final byte[] hexData) throws RuntimeException {
        byte[] deviceSalt = null;
        byte[] devicePubKey = null;
        try {
            if (hexData == null) {
                throw protocol("No response from device");
            }
            final SessionData responseData = SessionData.parseFrom(hexData);
            if (responseData.getSecVer() != SecSchemeVersion.SecScheme2) {
                throw protocol("Security version mismatch");
            }
            final Sec2Payload sec2 = responseData.getSec2();
            if (!sec2.hasSr0() ||
                    sec2.getMsg() != Sec2MsgType.S2Session_Response0) {
                throw protocol("Unexpected Security 2 response payload");
            }
            final S2SessionResp0 resp0 = sec2.getSr0();
            if (resp0.getStatus() != Status.Success) {
                throw statusFailure(resp0.getStatus(), false);
            }
            if (resp0.getDevicePubkey().isEmpty() || resp0.getDeviceSalt().isEmpty()) {
                throw protocol("Security 2 response is missing material");
            }

            deviceSalt = resp0.getDeviceSalt().toByteArray();
            devicePubKey = resp0.getDevicePubkey().toByteArray();

            /* The Device Link salt is a fixed 16-byte value (SALT_LEN in
             * security2.c). A shorter salt means the device did not emit the
             * full fixed-width value; reject it instead of guessing. */
            if (deviceSalt.length != SALT_BYTES) {
                throw protocol("Security 2 device salt must be " + SALT_BYTES + " bytes");
            }
            /* B is the minimal positive encoding from esp_mpi_to_bin(); it
             * cannot exceed the group size. */
            if (devicePubKey.length > PUBLIC_KEY_BYTES) {
                throw protocol("Security 2 device public key is too long");
            }

            final BigInteger salt = BigIntegerUtils.bigIntegerFromBytes(deviceSalt);
            devicePublicKey = BigIntegerUtils.bigIntegerFromBytes(devicePubKey);

            /* B must be a positive group element strictly below N; a value at
             * or above the group size (or zero) is not a valid public value. */
            final SRP6CryptoParams params = SRP6CryptoParams.getInstance(3072, "SHA-512");
            if (devicePublicKey.signum() <= 0 || devicePublicKey.compareTo(params.N) >= 0) {
                throw protocol("Security 2 device public key is outside the group");
            }

            try {
                final SRP6ClientCredentials clientCredentials =
                    client.step2_for_client_evidence(params, salt, devicePublicKey, deviceSalt);
                final BigInteger M1 = clientCredentials.M1;
                clientProof = BigIntegerUtils.unsignedFixed(M1, DIGEST_BYTES);
            } catch (SRP6Exception e) {
                throw srpFailure("SRP client evidence generation failed", e);
            }
        } catch (InvalidProtocolBufferException e) {
            throw protocol("Malformed Security 2 response", e);
        } finally {
            if (deviceSalt != null) Arrays.fill(deviceSalt, (byte) 0);
            if (devicePubKey != null) Arrays.fill(devicePubKey, (byte) 0);
        }
    }

    private void processStep1Response(final byte[] hexData) throws RuntimeException {
        byte[] deviceProof = null;
        try {
            if (hexData == null) {
                throw protocol("No response from device");
            }

            final SessionData responseData = SessionData.parseFrom(hexData);
            if (responseData.getSecVer() != SecSchemeVersion.SecScheme2) {
                throw protocol("Security version mismatch");
            }
            final Sec2Payload sec2 = responseData.getSec2();
            if (!sec2.hasSr1() ||
                    sec2.getMsg() != Sec2MsgType.S2Session_Response1) {
                throw protocol("Unexpected Security 2 response payload");
            }
            final S2SessionResp1 resp1 = sec2.getSr1();
            if (resp1.getStatus() != Status.Success) {
                throw statusFailure(resp1.getStatus(), true);
            }
            if (resp1.getDeviceProof().isEmpty() || resp1.getDeviceNonce().isEmpty()) {
                throw protocol("Security 2 response is missing material");
            }
            final int nonceLength = resp1.getDeviceNonce().size();
            if (nonceLength != 12) {
                throw protocol("Security 2 nonce must be 12 bytes");
            }

            deviceProof = resp1.getDeviceProof().toByteArray();
            if (deviceProof.length != DIGEST_BYTES) {
                throw protocol("Security 2 device proof must be " + DIGEST_BYTES + " bytes");
            }
            deviceNonce = resp1.getDeviceNonce().toByteArray();

            counter = ((long) (deviceNonce[8] & 0xFF) << 24) |
                ((long) (deviceNonce[9] & 0xFF) << 16) |
                ((long) (deviceNonce[10] & 0xFF) << 8) |
                (deviceNonce[11] & 0xFFL);
            if (counter != 1) {
                throw protocol("Security 2 counter must start at 1");
            }

            try {
                client.step3(BigIntegerUtils.bigIntegerFromBytes(deviceProof));
            } catch (SRP6Exception e) {
                if (e.getCauseType() == SRP6Exception.CauseType.BAD_CREDENTIALS) {
                    throw authentication("SRP server proof verification failed", e);
                }
                throw srpFailure("SRP server proof verification failed", e);
            }

            /* The shared session key is the raw 64-byte SHA-512 digest; the
             * minimal integer encoding would shift the AES key whenever the
             * digest starts with a zero byte. */
            sharedKey = BigIntegerUtils.unsignedFixed(client.K, DIGEST_BYTES);
            key = Arrays.copyOfRange(sharedKey, 0, AES_KEY_BYTES);
            clearHandshakeSecrets();

        } catch (InvalidProtocolBufferException e) {
            throw protocol("Malformed Security 2 response", e);
        } finally {
            if (deviceProof != null) Arrays.fill(deviceProof, (byte) 0);
        }
    }

    @Override
    public synchronized byte[] encrypt(final byte[] data) {
        return crypt(Cipher.ENCRYPT_MODE, data, "encryption", false);
    }

    @Override
    public synchronized byte[] decrypt(final byte[] data) {
        return crypt(Cipher.DECRYPT_MODE, data, "decryption", true);
    }

    /**
     * Wipes every retained secret and releases the SRP session.
     */
    public synchronized void close() {
        if (closed) return;
        closed = true;
        wipeSecrets();
    }

    /**
     * AES-GCM crypt for one protected application message.
     *
     * <p>Counter convention (patch version 1): the session keeps one shared
     * 32-bit counter that starts at 1 (read from the final four bytes of the
     * Resp1 device nonce and validated at handshake completion) and is
     * incremented after BOTH encrypt and decrypt, matching the ESP-IDF
     * Security 2 adapter where every protected message in either direction
     * consumes one counter value. The nonce is the first eight bytes of the
     * device nonce followed by the counter in big-endian order.
     *
     * <p>Note: this convention is asserted by the in-repository handshake
     * tests only; the pinned contract does not freeze the counter rule
     * (the `security_adapter.json` fixture is descriptive). Real-device
     * verification is tracked in DEVICE_LINK_HARDWARE_VALIDATION.md.
     */
    private byte[] crypt(
        final int mode,
        final byte[] data,
        final String operation,
        final boolean allowFinalCounter
    ) {
        ensureOpen();
        if (key == null || deviceNonce == null || cipher == null) {
            throw new Security2Exception(
                Security2Exception.Kind.SESSION,
                "Security 2 session is not authenticated"
            );
        }

        final SecretKeySpec secretKeySpec = new SecretKeySpec(key, "AES");
        GCMParameterSpec parameterSpec = new GCMParameterSpec(128, deviceNonce, 0, deviceNonce.length);
        byte[] nonce = null;
        final long operationCounter = counter;
        if (secPatchVersion == 1) {
            if (operationCounter < 1 || operationCounter > MAX_OPERATION_COUNTER) {
                close();
                throw new Security2Exception(
                    Security2Exception.Kind.SESSION,
                    "Security 2 counter exhausted"
                );
            }
            if (operationCounter == MAX_OPERATION_COUNTER && !allowFinalCounter) {
                close();
                throw new Security2Exception(
                    Security2Exception.Kind.SESSION,
                    "Security 2 counter cannot begin a request"
                );
            }
            nonce = new byte[12];
            System.arraycopy(deviceNonce, 0, nonce, 0, 8);
            System.arraycopy(intToBigEndian((int) operationCounter), 0, nonce, 8, 4);
            parameterSpec = new GCMParameterSpec(128, nonce);
        }

        try {
            cipher.init(mode, secretKeySpec, parameterSpec);
            final byte[] result = cipher.doFinal(data);
            if (secPatchVersion == 1) {
                counter = operationCounter + 1;
                if (operationCounter == MAX_OPERATION_COUNTER) {
                    close();
                }
            }
            return result;
        } catch (InvalidAlgorithmParameterException | InvalidKeyException e) {
            close();
            throw new Security2Exception(
                Security2Exception.Kind.SESSION,
                "Security 2 " + operation + " initialization failed",
                e
            );
        } catch (BadPaddingException | IllegalBlockSizeException e) {
            close();
            throw new Security2Exception(
                Security2Exception.Kind.PROTOCOL,
                "Security 2 " + operation + " failed",
                e
            );
        } finally {
            if (nonce != null) Arrays.fill(nonce, (byte) 0);
        }
    }

    private void wipeSecrets() {
        if (key != null) {
            Arrays.fill(key, (byte) 0);
            key = null;
        }
        if (sharedKey != null) {
            Arrays.fill(sharedKey, (byte) 0);
            sharedKey = null;
        }
        if (deviceNonce != null) {
            Arrays.fill(deviceNonce, (byte) 0);
            deviceNonce = null;
        }
        if (clientProof != null) {
            Arrays.fill(clientProof, (byte) 0);
            clientProof = null;
        }
        if (userName != null) {
            Arrays.fill(userName, (byte) 0);
            userName = null;
        }
        clientPublicKey = null;
        devicePublicKey = null;
        if (client != null) {
            client.wipe();
            client = null;
        }
        cipher = null;
        sessionState = SESSION_STATE_FINISHED;
    }

    private void clearHandshakeSecrets() {
        if (sharedKey != null) {
            Arrays.fill(sharedKey, (byte) 0);
            sharedKey = null;
        }
        if (clientProof != null) {
            Arrays.fill(clientProof, (byte) 0);
            clientProof = null;
        }
        if (userName != null) {
            Arrays.fill(userName, (byte) 0);
            userName = null;
        }
        clientPublicKey = null;
        devicePublicKey = null;
        if (client != null) {
            client.wipe();
            client = null;
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new Security2Exception(
                Security2Exception.Kind.SESSION,
                "Security 2 session is closed"
            );
        }
    }

    private static Security2Exception protocol(final String message) {
        return new Security2Exception(Security2Exception.Kind.PROTOCOL, message);
    }

    private static Security2Exception protocol(final String message, final Throwable cause) {
        return new Security2Exception(Security2Exception.Kind.PROTOCOL, message, cause);
    }

    private static Security2Exception authentication(final String message) {
        return new Security2Exception(Security2Exception.Kind.AUTHENTICATION, message);
    }

    private static Security2Exception authentication(final String message, final Throwable cause) {
        return new Security2Exception(Security2Exception.Kind.AUTHENTICATION, message, cause);
    }

    private static Security2Exception session(final String message) {
        return new Security2Exception(Security2Exception.Kind.SESSION, message);
    }

    private static Security2Exception statusFailure(
        final Status status,
        final boolean proofStage
    ) {
        if (proofStage && status == Status.InvalidSession) {
            return authentication("Security 2 credential proof was rejected");
        }
        switch (status) {
            case InvalidSecScheme:
            case InvalidProto:
            case InvalidArgument:
                return protocol("Security 2 handshake rejected protocol status " + status);
            case TooManySessions:
            case InternalError:
            case CryptoError:
            case InvalidSession:
                return session("Security 2 handshake failed with session status " + status);
            default:
                return protocol("Security 2 handshake returned unknown status " + status);
        }
    }

    private static Security2Exception srpFailure(final String message, final SRP6Exception cause) {
        if (cause.getCauseType() == SRP6Exception.CauseType.BAD_CREDENTIALS) {
            return authentication(message, cause);
        }
        return protocol(message, cause);
    }

    private byte[] intToBigEndian(final int value) {
        return new byte[]{
            (byte) (value >> 24),
            (byte) (value >> 16),
            (byte) (value >> 8),
            (byte) value,
        };
    }

    private static final long MAX_OPERATION_COUNTER = 0xFFFF_FFFFL;
}
