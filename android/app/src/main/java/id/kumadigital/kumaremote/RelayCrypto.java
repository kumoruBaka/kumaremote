package id.kumadigital.kumaremote;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Relay session cryptography, exactly as docs/PROTOCOL.md specifies.
 * Pure Java (no Android APIs) so it can be unit tested on a desktop JDK.
 *
 * Fresh P-256 key pair per session, ECDH, HKDF-SHA256 with
 * salt = SHA-256(phonePub || controllerPub) and info "kuma-remote-relay-v1",
 * then AES-256-GCM with a random 12 byte IV and the direction string as
 * additional data. Public keys travel as base64 SubjectPublicKeyInfo DER.
 */
public final class RelayCrypto {
    public static final String AAD_CONTROLLER_TO_PHONE = "controller->phone";
    public static final String AAD_PHONE_TO_CONTROLLER = "phone->controller";
    private static final byte[] HKDF_INFO =
            "kuma-remote-relay-v1".getBytes(StandardCharsets.UTF_8);
    private static final SecureRandom RANDOM = new SecureRandom();

    private RelayCrypto() { }

    public static KeyPair generateKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"), RANDOM);
        return generator.generateKeyPair();
    }

    /** SubjectPublicKeyInfo DER bytes of a public key. */
    public static byte[] publicKeyBytes(KeyPair keyPair) {
        return keyPair.getPublic().getEncoded();
    }

    public static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    public static byte[] fromBase64(String text) {
        return Base64.getDecoder().decode(text);
    }

    /**
     * Derives the 32 byte session key. Argument order matters: the salt is
     * SHA-256(phonePub || controllerPub) no matter which side computes it.
     */
    public static byte[] deriveSessionKey(KeyPair ownKeyPair, byte[] phonePub,
                                          byte[] controllerPub, byte[] peerPub)
            throws Exception {
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(ownKeyPair.getPrivate());
        agreement.doPhase(KeyFactory.getInstance("EC")
                .generatePublic(new X509EncodedKeySpec(peerPub)), true);
        byte[] sharedSecret = agreement.generateSecret();
        try {
            return hkdfSha256(sharedSecret, sessionHash(phonePub, controllerPub),
                    HKDF_INFO, 32);
        } finally {
            java.util.Arrays.fill(sharedSecret, (byte) 0);
        }
    }

    /** SHA-256(phonePub || controllerPub): HKDF salt and fingerprint source. */
    public static byte[] sessionHash(byte[] phonePub, byte[] controllerPub) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(phonePub);
        digest.update(controllerPub);
        return digest.digest();
    }

    /** First 8 bytes of the session hash, hex in groups of four characters. */
    public static String fingerprint(byte[] phonePub, byte[] controllerPub) throws Exception {
        byte[] hash = sessionHash(phonePub, controllerPub);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i > 0 && i % 2 == 0) out.append('-');
            out.append(String.format("%02x", hash[i] & 0xFF));
        }
        return out.toString();
    }

    /** RFC 5869 HKDF with SHA-256. */
    public static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int length)
            throws Exception {
        byte[] effectiveSalt = salt;
        if (effectiveSalt == null || effectiveSalt.length == 0) {
            effectiveSalt = new byte[32];
        }
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(effectiveSalt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        byte[] okm = new byte[length];
        byte[] previous = new byte[0];
        int done = 0;
        int counter = 1;
        while (done < length) {
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(previous);
            if (info != null) mac.update(info);
            mac.update((byte) counter++);
            previous = mac.doFinal();
            int take = Math.min(previous.length, length - done);
            System.arraycopy(previous, 0, okm, done, take);
            done += take;
        }
        java.util.Arrays.fill(prk, (byte) 0);
        return okm;
    }

    public static final class Encrypted {
        public final byte[] iv;
        public final byte[] data; // ciphertext with the GCM tag appended

        Encrypted(byte[] iv, byte[] data) {
            this.iv = iv;
            this.data = data;
        }
    }

    public static Encrypted encrypt(byte[] sessionKey, String aad, byte[] plaintext)
            throws Exception {
        byte[] iv = new byte[12];
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(sessionKey, "AES"),
                new GCMParameterSpec(128, iv));
        cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        return new Encrypted(iv, cipher.doFinal(plaintext));
    }

    public static byte[] decrypt(byte[] sessionKey, String aad, byte[] iv, byte[] data)
            throws Exception {
        if (iv == null || iv.length != 12) {
            throw new IllegalArgumentException("IV must be 12 bytes");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(sessionKey, "AES"),
                new GCMParameterSpec(128, iv));
        cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        return cipher.doFinal(data);
    }
}
