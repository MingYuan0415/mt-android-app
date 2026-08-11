// Espressif Security 2 client evidence routine for the server proof M2.
//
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

package com.microtech.link.security.srp6a;

import java.math.BigInteger;
import java.security.MessageDigest;

/**
 * Computes the server evidence message M2 = H(A | M1 | K) using the
 * Espressif Security 2 wire encodings: A as the fixed 384-byte public key,
 * and M1 and K as the raw 64-byte SHA-512 digests.
 *
 * <p>Matches {@code esp_srp_exchange_proofs()} in the ESP-IDF protocomm
 * component; the Nimbus default routine hashes the minimal positive
 * encodings and would produce a different digest whenever A, M1, or K
 * starts with a zero byte.
 */
public class EspressifServerEvidenceRoutine implements ServerEvidenceRoutine {

    @Override
    public BigInteger computeServerEvidence(final SRP6CryptoParams cryptoParams,
                                            final SRP6ServerEvidenceContext ctx) {

        final MessageDigest digest = cryptoParams.getMessageDigestInstance();

        digest.update(BigIntegerUtils.unsignedFixed(ctx.A, 384));
        digest.update(BigIntegerUtils.unsignedFixed(ctx.M1, 64));
        digest.update(BigIntegerUtils.unsignedFixed(ctx.S, 64));

        return BigIntegerUtils.bigIntegerFromBytes(digest.digest());
    }
}
