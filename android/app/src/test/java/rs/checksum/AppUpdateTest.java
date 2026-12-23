package rs.checksum;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class AppUpdateTest {
    private static final String SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private static final AppUpdate.Release RELEASE = new AppUpdate.Release(15, "0.8.1", 3, SHA);

    @Test public void rejectsInvalidReleaseDetails() {
        assertThrows(IllegalArgumentException.class, () -> new AppUpdate.Release(0, "1.0", 3, SHA));
        assertThrows(IllegalArgumentException.class, () -> new AppUpdate.Release(1, "1x0", 3, SHA));
        assertThrows(IllegalArgumentException.class, () -> new AppUpdate.Release(1, "1.0", 0, SHA));
        assertThrows(IllegalArgumentException.class, () -> new AppUpdate.Release(1, "1.0", 134217729, SHA));
        assertThrows(IllegalArgumentException.class, () -> new AppUpdate.Release(1, "1.0", 3, "../abc"));
    }

    private void copy(String data, ByteArrayOutputStream out) throws Exception {
        AppUpdate.copyChecked(new ByteArrayInputStream(data.getBytes(StandardCharsets.US_ASCII)), out, RELEASE);
    }

    @Test public void copiesOnlyTheExpectedBytes() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy("abc", out);
        assertEquals("abc", out.toString("US-ASCII"));
        out.reset();
        assertThrows(FamilyApi.Failure.class, () -> copy("abcd", out));
        assertTrue(out.size() <= RELEASE.size());
        assertThrows(FamilyApi.Failure.class, () -> copy("ab", out));
        assertThrows(FamilyApi.Failure.class, () -> copy("xyz", out));
    }

    @Test public void comparesEverySignerRegardlessOfOrder() {
        String[] installed = {"a", "b"};
        assertTrue(AppUpdate.sameSigners(installed, new String[]{"b", "a"}));
        assertFalse(AppUpdate.sameSigners(installed, new String[]{"a", "c"}));
        assertFalse(AppUpdate.sameSigners(installed, new String[]{"a"}));
        assertFalse(AppUpdate.sameSigners(installed, null));
        assertFalse(AppUpdate.sameSigners(new String[0], new String[0]));
    }
}
