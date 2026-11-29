package com.termux.terminal;

import java.util.ArrayList;
import java.util.List;

public class TerminalUrlExtractorTest extends TerminalTestCase {

	private static String osc8(String uri, String label) {
		return "\033]8;;" + uri + "\033\\" + label + "\033]8;;\033\\";
	}

	public void testOsc8WinsOverHiddenWrappedLabel() {
		withTerminalSized(20, 4);
		enterString("  " + osc8("https://antigravity.google/docs/cli/reference", "查看文档") + "\r\n");
		enterString("  " + osc8("https://antigravity.google/docs/cli/reference", "继续") + "\r\n");

		TerminalUrlExtractor.TapLinkCandidate c1 = TerminalUrlExtractor.extractTapCandidate(mTerminal, 3, 0);
		assertNotNull(c1);
		assertTrue(c1.isOsc8);
		assertEquals("https://antigravity.google/docs/cli/reference", c1.text);

		TerminalUrlExtractor.TapLinkCandidate c2 = TerminalUrlExtractor.extractTapCandidate(mTerminal, 2, 1);
		assertNotNull(c2);
		assertTrue(c2.isOsc8);
		assertEquals("https://antigravity.google/docs/cli/reference", c2.text);
	}

	public void testPaddedMultiLineUrlInTuiLayout() {
		// Simulates agy 2-space left/right margin padding across 3 rows on a 42-col screen.
		withTerminalSized(42, 6);
		enterString("  See https://github.com/termux/termux-a  \r\n");
		enterString("  pp/pull/5390/files#diff-1234567890abcd  \r\n");
		enterString("  ef99 for details.\r\n");

		String expected = "https://github.com/termux/termux-app/pull/5390/files#diff-1234567890abcdef99";

		// Tap row 0 (head of URL)
		TerminalUrlExtractor.TapLinkCandidate row0 = TerminalUrlExtractor.extractTapCandidate(mTerminal, 10, 0);
		assertNotNull(row0);
		assertFalse(row0.isOsc8);
		assertEquals(expected, row0.text);

		// Tap row 1 (middle continuation line)
		TerminalUrlExtractor.TapLinkCandidate row1 = TerminalUrlExtractor.extractTapCandidate(mTerminal, 6, 1);
		assertNotNull(row1);
		assertEquals(expected, row1.text);

		// Tap row 2 (tail continuation token)
		TerminalUrlExtractor.TapLinkCandidate row2 = TerminalUrlExtractor.extractTapCandidate(mTerminal, 3, 2);
		assertNotNull(row2);
		assertEquals(expected, row2.text);

		// Tap row 2 on "details." (must NOT stitch with URL)
		TerminalUrlExtractor.TapLinkCandidate prose = TerminalUrlExtractor.extractTapCandidate(mTerminal, 12, 2);
		assertNotNull(prose);
		assertEquals("details.", prose.text);
	}

	public void testListHangingIndentWithParens() {
		withTerminalSized(42, 5);
		enterString("  - Docs (https://antigravity.google/doc\r\n");
		enterString("    s/cli/reference#hyperlinks) end\r\n");

		TerminalUrlExtractor.TapLinkCandidate tap = TerminalUrlExtractor.extractTapCandidate(mTerminal, 8, 1);
		assertNotNull(tap);
		assertEquals("(https://antigravity.google/docs/cli/reference#hyperlinks)", tap.text);
	}

	public void testStyledLinkDoesNotGlueNextLinePlainProse() {
		withTerminalSized(42, 4);
		// Cyan + underline URL ending close to right edge, followed by unstyled prose on next line.
		enterString("  See \033[4;36mhttps://antigravity.google/docs\033[0m\r\n");
		enterString("  documentation for details.\r\n");

		TerminalUrlExtractor.TapLinkCandidate tap = TerminalUrlExtractor.extractTapCandidate(mTerminal, 12, 0);
		assertNotNull(tap);
		assertEquals("https://antigravity.google/docs", tap.text);
	}

	public void testStyledLinkStitchesAcrossWiderRightGap() {
		withTerminalSized(46, 4);
		// Link intentionally wrapped early by TUI while keeping identical cyan+underline style.
		enterString("  See \033[4;36mhttps://antigravity.google/docs/\033[0m\r\n");
		enterString("  \033[4;36mcli/reference\033[0m and more\r\n");

		TerminalUrlExtractor.TapLinkCandidate tap = TerminalUrlExtractor.extractTapCandidate(mTerminal, 5, 1);
		assertNotNull(tap);
		assertEquals("https://antigravity.google/docs/cli/reference", tap.text);
	}

	public void testParagraphTintedBlockquoteDoesNotGluePlainProse() {
		withTerminalSized(42, 4);
		// Whole blockquote is dimmed grey; URL ends with a large gap before "hello world".
		enterString("\033[2;37m  │ Visit https://a.com\r\n");
		enterString("  │ hello world\033[0m\r\n");

		TerminalUrlExtractor.TapLinkCandidate tap = TerminalUrlExtractor.extractTapCandidate(mTerminal, 14, 0);
		assertNotNull(tap);
		assertEquals("https://a.com", tap.text);
	}

	public void testBlockquoteAndBoxBorderMultiLineUrls() {
		withTerminalSized(40, 6);
		enterString("  │ https://github.com/termux/termux-a  \r\n");
		enterString("  │ pp/issues/5368                      \r\n");
		enterString("  > https://example.com/quoted/long/pa  \r\n");
		enterString("  > th/here                             \r\n");
		enterString("│ https://example.org/boxed/very/long/ │\r\n");
		enterString("│ tail                                 │");

		assertEquals("https://github.com/termux/termux-app/issues/5368",
			TerminalUrlExtractor.extractTapCandidate(mTerminal, 6, 1).text);
		assertEquals("https://example.com/quoted/long/path/here",
			TerminalUrlExtractor.extractTapCandidate(mTerminal, 5, 3).text);
		assertEquals("https://example.org/boxed/very/long/tail",
			TerminalUrlExtractor.extractTapCandidate(mTerminal, 3, 5).text);
	}

	public void testVerticalSplitPaneIsolatesUrlToItsPane() {
		withTerminalSized(44, 4);
		enterString("left col │ https://example.com/pane/ri  \r\n");
		enterString("more txt │ ght/url                      \r\n");

		TerminalUrlExtractor.TapLinkCandidate tap = TerminalUrlExtractor.extractTapCandidate(mTerminal, 13, 1);
		assertNotNull(tap);
		assertEquals("https://example.com/pane/right/url", tap.text);
	}

	public void testConsecutiveUrlsAndBulletsDoNotGlue() {
		withTerminalSized(40, 5);
		enterString("  https://example.com/first-very-long1  \r\n");
		enterString("  https://example.com/second-url        \r\n");
		enterString("  https://example.com/third-very-long3  \r\n");
		enterString("  - bullet item                         \r\n");

		assertEquals("https://example.com/first-very-long1",
			TerminalUrlExtractor.extractTapCandidate(mTerminal, 5, 0).text);
		assertEquals("https://example.com/second-url",
			TerminalUrlExtractor.extractTapCandidate(mTerminal, 5, 1).text);
		assertEquals("https://example.com/third-very-long3",
			TerminalUrlExtractor.extractTapCandidate(mTerminal, 5, 2).text);
	}

	public void testScrolledIntoTranscriptWithCjkPrefix() {
		withTerminalSized(36, 3);
		enterString("  中文 https://example.com/scroll/  \r\n");
		enterString("  back/path                         \r\n");
		enterString("line3\r\n");
		enterString("line4\r\n");

		// Row 0 scrolled into transcript at external row -2, row 1 at -1.
		TerminalUrlExtractor.TapLinkCandidate tap = TerminalUrlExtractor.extractTapCandidate(mTerminal, 4, -1);
		assertNotNull(tap);
		assertEquals("https://example.com/scroll/back/path", tap.text);
	}

	public void testCollectTranscriptLinksMergesOsc8AndStitchedWithoutTruncatedDup() {
		withTerminalSized(40, 5);
		// OSC 8 link with truncated visible URL label: plain pass must NOT emit the truncated string.
		enterString("  " + osc8("https://example.com/full/osc8/target", "https://example.com/fu...") + "\r\n");
		// Plain padded multi-line URL.
		enterString("  https://github.com/termux/termux-app  \r\n");
		enterString("  /pull/5390                            \r\n");

		List<TerminalUrlExtractor.TranscriptLinkEntry> entries = TerminalUrlExtractor.collectTranscriptLinks(mTerminal);
		List<String> osc8Uris = new ArrayList<>();
		List<String> plainBlocks = new ArrayList<>();
		for (TerminalUrlExtractor.TranscriptLinkEntry e : entries) {
			if (e.isOsc8) osc8Uris.add(e.text);
			else plainBlocks.add(e.text);
		}

		assertEquals(1, osc8Uris.size());
		assertEquals("https://example.com/full/osc8/target", osc8Uris.get(0));
		assertEquals(1, plainBlocks.size());
		assertEquals("https://github.com/termux/termux-app/pull/5390", plainBlocks.get(0));
	}

	public void testTrailingScrollbarThumbAndTrackDoNotBreakUrl() {
		withTerminalSized(40, 4);
		// Row 0 has scrollbar thumb '█' at col 39, Row 1 has track '░' at col 39, Row 2 has blank track.
		enterString("  https://github.com/termux/termux-ap █\r\n");
		enterString("  p/pull/5390/files#diff-1234567890ab ░\r\n");
		enterString("  cdef                                  \r\n");

		String expected = "https://github.com/termux/termux-app/pull/5390/files#diff-1234567890abcdef";
		assertEquals(expected, TerminalUrlExtractor.extractTapCandidate(mTerminal, 5, 0).text);
		assertEquals(expected, TerminalUrlExtractor.extractTapCandidate(mTerminal, 5, 1).text);
		assertEquals(expected, TerminalUrlExtractor.extractTapCandidate(mTerminal, 3, 2).text);
	}
}
