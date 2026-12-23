package rs.checksum;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** A fresh provider-generated IV per record. Bind records to both the account and the file. */
final class OfflineCipher {
    private static final int IV_SIZE = 12;

    static byte[] encrypt(SecretKey key, String name, String value) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
        byte[] iv = cipher.getIV();
        if (iv.length != IV_SIZE) throw new GeneralSecurityException();
        byte[] bytes = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
        byte[] record = Arrays.copyOf(iv, IV_SIZE + bytes.length);
        System.arraycopy(bytes, 0, record, IV_SIZE, bytes.length);
        return record;
    }

    static String decrypt(SecretKey key, String name, byte[] record) throws GeneralSecurityException {
        if (record.length < IV_SIZE + 16) throw new GeneralSecurityException();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, record, 0, IV_SIZE));
        cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
        return new String(cipher.doFinal(record, IV_SIZE, record.length - IV_SIZE), StandardCharsets.UTF_8);
    }
}
