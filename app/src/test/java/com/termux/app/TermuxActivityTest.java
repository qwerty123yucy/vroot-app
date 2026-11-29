package com.termux.app;

import com.termux.shared.data.UrlUtils;

import org.junit.Assert;
import org.junit.Test;

import java.util.Collections;
import java.util.LinkedHashSet;

public class TermuxActivityTest {

    private void assertUrlsAre(String text, String... urls) {
        LinkedHashSet<String> expected = new LinkedHashSet<>();
        Collections.addAll(expected, urls);
        Assert.assertEquals(expected, UrlUtils.extractUrls(text));
    }

    @Test
    public void testExtractUrls() {
        assertUrlsAre("hello http://example.com world", "http://example.com");

        assertUrlsAre("http://example.com\nhttp://another.com", "http://example.com", "http://another.com");

        assertUrlsAre("hello http://example.com world and http://more.example.com with secure https://more.example.com",
            "http://example.com", "http://more.example.com", "https://more.example.com");

        assertUrlsAre("hello https://example.com/#bar https://example.com/foo#bar",
            "https://example.com/#bar", "https://example.com/foo#bar");

        // Balanced-delimiter & trailing punctuation trimming:
        assertUrlsAre("Docs (https://antigravity.google/docs).",
            "https://antigravity.google/docs");
        assertUrlsAre("Wiki https://en.wikipedia.org/wiki/Foo_(bar), end",
            "https://en.wikipedia.org/wiki/Foo_(bar)");
        assertUrlsAre("Wrapped (https://en.wikipedia.org/wiki/Foo_(bar));",
            "https://en.wikipedia.org/wiki/Foo_(bar)");
    }

    @Test
    public void testExtractUrlAtOffset() {
        String s = "[Title](https://antigravity.google/docs)";
        Assert.assertNull(UrlUtils.extractUrlAtOffset(s, 2)); // inside "[Title]"
        Assert.assertEquals("https://antigravity.google/docs", UrlUtils.extractUrlAtOffset(s, 8));
        Assert.assertEquals("https://antigravity.google/docs", UrlUtils.extractUrlAtOffset(s, 38));
        Assert.assertNull(UrlUtils.extractUrlAtOffset(s, 39)); // trailing ')'
    }

    @Test
    public void testExtractLocalFilePath() {
        Assert.assertEquals("/root/termux-app/build-release.sh#L1-L38",
            UrlUtils.extractLocalFilePath("file:///root/termux-app/build-release.sh#L1-L38"));
        Assert.assertEquals("/root/my dir/a+b.txt",
            UrlUtils.extractLocalFilePath("file://localhost/root/my%20dir/a+b.txt"));
        Assert.assertNull(UrlUtils.extractLocalFilePath("https://example.com"));
    }

}
