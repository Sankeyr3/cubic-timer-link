package com.hatopigeon.cubictimer.utils;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class UpdaterTest {
    @Test
    public void comparesVersions() {
        assertTrue(Updater.compare("3.9.0-link5", "3.9.0-link4") > 0);
        assertTrue(Updater.compare("3.9.0-link10", "3.9.0-link9") > 0);
        assertTrue(Updater.compare("3.10.0-link6", "3.9.0-link7") > 0);
        assertTrue(Updater.compare("3.9.0-link4", "3.9.0-link5") < 0);
        assertEquals(0, Updater.compare("3.9.0-link5", "3.9.0-link5"));
    }

    @Test
    public void readsTheRelease() throws Exception {
        Updater.Release release = Updater.Release.parse("{\"tag_name\": \"v3.9.0-link4\", \"assets\": ["
                + "{\"name\": \"notes.txt\", \"browser_download_url\": \"https://example.com/notes.txt\"},"
                + "{\"name\": \"a.apk\", \"browser_download_url\": \"https://example.com/a.apk\"}]}");
        assertEquals("3.9.0-link4", release.version);
        assertEquals("https://example.com/a.apk", release.apk);
        assertNull(Updater.Release.parse("{\"tag_name\": \"v3.9.0-link4\", \"assets\": []}"));
    }
}
