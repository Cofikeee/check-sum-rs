package rs.checksum;

import org.junit.Test;

import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

import static org.junit.Assert.*;

public class OfflineCipherTest {
    @Test public void freshNonceAndRoundTripForHistoryAndLargeChatDraft() throws Exception {
        SecretKey key = KeyGenerator.getInstance("AES").generateKey();
        String draft = "{\"text\":\"Молоко\",\"photo\":\"" + "a".repeat(1024 * 1024) + "\"}";
        byte[] first = OfflineCipher.encrypt(key, "alice/chat", draft);
        byte[] second = OfflineCipher.encrypt(key, "alice/chat", draft);
        assertFalse(Arrays.equals(first, second));
        assertEquals(draft, OfflineCipher.decrypt(key, "alice/chat", first));
    }

    @Test public void cannotMoveRecordToAnotherMonthOrAccount() throws Exception {
        SecretKey key = KeyGenerator.getInstance("AES").generateKey();
        byte[] data = OfflineCipher.encrypt(key, "alice/2026-11", "Данные чека");
        assertThrows(GeneralSecurityException.class, () -> OfflineCipher.decrypt(key, "bob/2026-11", data));
        assertThrows(GeneralSecurityException.class, () -> OfflineCipher.decrypt(key, "alice/2026-10", data));
    }

    @Test public void corruptOrPartialOutboxIsNeverReadAsAnEmptyQueue() throws Exception {
        SecretKey key = KeyGenerator.getInstance("AES").generateKey();
        byte[] data = OfflineCipher.encrypt(key, "alice/queue", "Удалить");
        data[12] ^= 1;
        assertThrows(GeneralSecurityException.class, () -> OfflineCipher.decrypt(key, "alice/queue", data));
        assertThrows(GeneralSecurityException.class, () -> OfflineCipher.decrypt(key, "alice/queue", new byte[12]));
    }
}
