// Nimbus SRP: Secure Remote Password (SRP-6a) protocol implementation for Java
//
//		Copyright (c) Connect2id Ltd. and others, 2011 - 2019

package com.microtech.link.security.srp6a;


import java.math.BigInteger;
import java.util.Arrays;


/**
 * Hexadecimal encoding and decoding utility.
 *
 * <p>Obtained from Apache Xerces and Aduna Software code on java2s.com.
 *
 * @author Vladimir Dzhuvinov
 * @author John Kim
 * @author others
 */
public class BigIntegerUtils {

	/**
	 * Encodes the specified big integer into a hex string.
	 *
	 * @param bigint the value to convert to a hexidecimal string
	 *
	 * @return The resulting hex encoded string or {@code null} if the
	 *         input is undefined.
	 */
	public static String toHex(final BigInteger bigint) {

		if (bigint == null)
			return null;

		return bigint.toString(16);
	}

	/**
	 * Decodes the specified hex string into a big integer.
	 *
	 * @param hex The hex encoded string to decode.
	 *
	 * @return The resulting big integer or {@code null} if decoding
	 *         failed.
	 */
	public static BigInteger fromHex(final String hex) {

		if (hex == null)
			return null;

		try {
			return new BigInteger(hex, 16);

		} catch (NumberFormatException e) {

			return null;
		}
	}

	/**
	 * Converts a byte array to a positive BigInteger
	 *
	 * @param bytes byte array in big endian unsigned RFC2945 format
	 *
	 * @return positive BigInteger containing the data of the supplied byte array
	 */
	public static BigInteger bigIntegerFromBytes(final byte[] bytes) {
		return new BigInteger(1, bytes);
	}

	/**
	 * Converts a BigInteger into a byte array ignoring the sign of the BigInteger, according to RFC2945 specification
	 *
	 * @param bigInteger BigInteger, must not be null, should not be negative
	 *
	 * @return byte array (leading byte is always != 0), empty array if BigInteger is zero.
	 */
	public static byte[] bigIntegerToBytes(final BigInteger bigInteger) {
		assert(bigInteger.signum() != -1); // NOSONAR
		byte[] bytes = bigInteger.toByteArray();
		if (bytes[0] == 0) {
			return Arrays.copyOfRange(bytes, 1, bytes.length);
		}
		return bytes;
	}

	/**
	 * Encodes the specified nonnegative big integer as an unsigned big-endian
	 * byte array of exactly {@code width} bytes, left-padded with zero bytes.
	 *
	 * <p>Espressif Security 2 requires fixed-width wire encodings for the
	 * client public key (384 bytes) and for raw SHA-512 digests (64 bytes);
	 * the minimal positive encoding produced by
	 * {@link #bigIntegerToBytes(BigInteger)} drops leading zero bytes and
	 * breaks the wire contract.
	 *
	 * @param bigInteger nonnegative big integer
	 * @param width      fixed output width in bytes
	 * @return the fixed-width unsigned big-endian encoding
	 * @throws IllegalArgumentException if the value does not fit in
	 *                                  {@code width} bytes
	 */
	public static byte[] unsignedFixed(final BigInteger bigInteger, final int width) {

		if (bigInteger == null)
			throw new IllegalArgumentException("BigInteger must not be null");

		if (bigInteger.signum() < 0)
			throw new IllegalArgumentException("BigInteger must not be negative");

		if (width <= 0)
			throw new IllegalArgumentException("width must be positive");

		final byte[] minimal = bigIntegerToBytes(bigInteger);

		if (minimal.length > width)
			throw new IllegalArgumentException("value does not fit in " + width + " bytes");

		final byte[] fixed = new byte[width];
		System.arraycopy(minimal, 0, fixed, width - minimal.length, minimal.length);
		return fixed;
	}

	/**
	 * Fixed-window (4-bit) modular exponentiation used for secret-exponent
	 * SRP computations.
	 *
	 * <p>{@link BigInteger#modPow} is not constant time; its loop count and
	 * internal branches depend on the exponent. This variant uses a fixed
	 * window over the exponent magnitude so the number of squarings per
	 * nibble is constant. The table lookup still branches on the window
	 * value, so this is a mitigation, not a fully constant-time ladder;
	 * blinding would additionally be required for hostile-channel use.
	 * The device link is a short-range local provisioning channel.
	 *
	 * @param base     base value, reduced modulo {@code modulus}
	 * @param exponent nonnegative exponent
	 * @param modulus  positive odd modulus
	 * @return {@code base ^ exponent mod modulus}
	 */
	public static BigInteger modPowFixedWindow(final BigInteger base, final BigInteger exponent, final BigInteger modulus) {

		if (base == null || exponent == null || modulus == null)
			throw new IllegalArgumentException("arguments must not be null");

		if (exponent.signum() < 0)
			throw new IllegalArgumentException("exponent must not be negative");

		if (modulus.signum() <= 0)
			throw new IllegalArgumentException("modulus must be positive");

		final BigInteger reduced = base.mod(modulus);

		if (reduced.signum() == 0)
			return BigInteger.ZERO;

		final BigInteger[] table = new BigInteger[16];
		table[0] = BigInteger.ONE;
		table[1] = reduced;
		for (int i = 2; i < table.length; i++) {
			table[i] = table[i - 1].multiply(reduced).mod(modulus);
		}

		final byte[] magnitude = exponent.toByteArray();
		BigInteger result = BigInteger.ONE;
		boolean leading = true;
		for (byte b : magnitude) {
			final int unsignedByte = b & 0xff;
			for (int shift = 4; shift >= 0; shift -= 4) {
				final int nibble = (unsignedByte >> shift) & 0x0f;
				if (leading) {
					if (nibble == 0)
						continue;
					result = table[nibble];
					leading = false;
				} else {
					result = result.multiply(result).mod(modulus);
					result = result.multiply(result).mod(modulus);
					result = result.multiply(result).mod(modulus);
					result = result.multiply(result).mod(modulus);
					if (nibble != 0)
						result = result.multiply(table[nibble]).mod(modulus);
				}
			}
		}
		return leading ? BigInteger.ONE : result;
	}

	/**
	 * Prevents instantiation.
	 */
	private BigIntegerUtils() {

		// do nothing
	}
}
