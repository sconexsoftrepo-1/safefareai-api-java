package com.safefare.fleet.vendor;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MediaUrlsTest {

    private final MediaUrls urls = new MediaUrls("https://y.gpstracktech.com");

    @Test
    void aVendorPathGetsTheBaseUrl() {
        assertThat(urls.resolve("/workoss/adas/a.jpg")).isEqualTo("https://y.gpstracktech.com/workoss/adas/a.jpg");
        assertThat(urls.resolve("workoss/adas/a.jpg")).isEqualTo("https://y.gpstracktech.com/workoss/adas/a.jpg");
    }

    @Test
    void aFullUrlIsLeftAlone() {
        assertThat(urls.resolve("http://vendor.test/a.mp4")).isEqualTo("http://vendor.test/a.mp4");
        assertThat(urls.resolve("HTTPS://vendor.test/a.mp4")).isEqualTo("HTTPS://vendor.test/a.mp4");
    }

    @Test
    void blankValuesAreNull() {
        assertThat(urls.resolve(null)).isNull();
        assertThat(urls.resolve("  ")).isNull();
    }

    @Test
    void aTrailingSlashOnTheBaseUrlDoesNotDoubleUp() {
        assertThat(new MediaUrls("https://y.gpstracktech.com/").resolve("/a.jpg")).isEqualTo("https://y.gpstracktech.com/a.jpg");
    }

    @Test
    void anEmptyBaseUrlLeavesThePathUnchanged() {
        assertThat(new MediaUrls("").resolve("/a.jpg")).isEqualTo("/a.jpg");
    }
}
