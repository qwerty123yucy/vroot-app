package com.termux.shared.data;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class UrlUtils {

    public static Pattern URL_MATCH_REGEX;

    public static Pattern getUrlMatchRegex() {
        if (URL_MATCH_REGEX != null) return URL_MATCH_REGEX;

        StringBuilder regex_sb = new StringBuilder();

        regex_sb.append("(");                       // Begin first matching group.
        regex_sb.append("(?:");                     // Begin scheme group.
        regex_sb.append("dav|");                    // The DAV proto.
        regex_sb.append("dict|");                   // The DICT proto.
        regex_sb.append("dns|");                    // The DNS proto.
        regex_sb.append("file|");                   // File path.
        regex_sb.append("finger|");                 // The Finger proto.
        regex_sb.append("ftp(?:s?)|");              // The FTP proto.
        regex_sb.append("git|");                    // The Git proto.
        regex_sb.append("gemini|");                 // The Gemini proto.
        regex_sb.append("gopher|");                 // The Gopher proto.
        regex_sb.append("http(?:s?)|");             // The HTTP proto.
        regex_sb.append("imap(?:s?)|");             // The IMAP proto.
        regex_sb.append("irc(?:[6s]?)|");           // The IRC proto.
        regex_sb.append("ip[fn]s|");                // The IPFS proto.
        regex_sb.append("ldap(?:s?)|");             // The LDAP proto.
        regex_sb.append("pop3(?:s?)|");             // The POP3 proto.
        regex_sb.append("redis(?:s?)|");            // The Redis proto.
        regex_sb.append("rsync|");                  // The Rsync proto.
        regex_sb.append("rtsp(?:[su]?)|");          // The RTSP proto.
        regex_sb.append("sftp|");                   // The SFTP proto.
        regex_sb.append("smb(?:s?)|");              // The SAMBA proto.
        regex_sb.append("smtp(?:s?)|");             // The SMTP proto.
        regex_sb.append("svn(?:(?:\\+ssh)?)|");     // The Subversion proto.
        regex_sb.append("tcp|");                    // The TCP proto.
        regex_sb.append("telnet|");                 // The Telnet proto.
        regex_sb.append("tftp|");                   // The TFTP proto.
        regex_sb.append("udp|");                    // The UDP proto.
        regex_sb.append("vnc|");                    // The VNC proto.
        regex_sb.append("ws(?:s?)");                // The Websocket proto.
        regex_sb.append(")://");                    // End scheme group.
        regex_sb.append(")");                       // End first matching group.


        // Begin second matching group.
        regex_sb.append("(");

        // User name and/or password in format 'user:pass@'.
        regex_sb.append("(?:\\S+(?::\\S*)?@)?");

        // Begin host group.
        regex_sb.append("(?:");

        // IP address (from http://www.regular-expressions.info/examples.html).
        regex_sb.append("(?:(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\\.){3}(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)|");

        // Host name or domain.
        regex_sb.append("(?:(?:[a-z\\u00a1-\\uffff0-9]-*)*[a-z\\u00a1-\\uffff0-9]+)(?:(?:\\.(?:[a-z\\u00a1-\\uffff0-9]-*)*[a-z\\u00a1-\\uffff0-9]+)*(?:\\.(?:[a-z\\u00a1-\\uffff]{2,})))?|");

        // Just path. Used in case of 'file://' scheme.
        regex_sb.append("/(?:(?:[a-z\\u00a1-\\uffff0-9]-*)*[a-z\\u00a1-\\uffff0-9]+)");

        // End host group.
        regex_sb.append(")");

        // Port number.
        regex_sb.append("(?::\\d{1,5})?");

        // Resource path with optional query string.
        regex_sb.append("(?:/[a-zA-Z0-9:@%\\-._~!$&()*+,;=?/]*)?");

        // Fragment.
        regex_sb.append("(?:#[a-zA-Z0-9:@%\\-._~!$&()*+,;=?/]*)?");

        // End second matching group.
        regex_sb.append(")");

        URL_MATCH_REGEX = Pattern.compile(
            regex_sb.toString(),
            Pattern.CASE_INSENSITIVE | Pattern.MULTILINE | Pattern.DOTALL);

        return URL_MATCH_REGEX;
    }

    public static LinkedHashSet<CharSequence> extractUrls(String text) {
        LinkedHashSet<CharSequence> urlSet = new LinkedHashSet<>();
        if (text == null || text.isEmpty()) return urlSet;
        Matcher matcher = getUrlMatchRegex().matcher(text);

        while (matcher.find()) {
            int matchStart = matcher.start(1);
            int matchEnd = matcher.end();
            String url = trimTrailingPunctuation(text.substring(matchStart, matchEnd));
            if (!url.isEmpty()) {
                urlSet.add(url);
            }
        }

        return urlSet;
    }

    /**
     * Extracts the URL covering {@code offset} inside {@code text}, or {@code null} if the offset
     * does not fall inside any matched URL.
     */
    public static String extractUrlAtOffset(String text, int offset) {
        if (text == null || text.isEmpty() || offset < 0 || offset >= text.length()) return null;
        Matcher matcher = getUrlMatchRegex().matcher(text);

        while (matcher.find()) {
            int matchStart = matcher.start(1);
            int matchEnd = matcher.end();
            String trimmed = trimTrailingPunctuation(text.substring(matchStart, matchEnd));
            int trimmedEnd = matchStart + trimmed.length();
            if (!trimmed.isEmpty() && offset >= matchStart && offset < trimmedEnd) {
                return trimmed;
            }
        }

        return null;
    }

    /**
     * Strips unmatched closing delimiters (e.g. the trailing {@code )} of {@code (https://example.com)})
     * and trailing sentence punctuation while preserving balanced parentheses inside URLs such as
     * Wikipedia paths ({@code https://en.wikipedia.org/wiki/Foo_(bar)}).
     */
    public static String trimTrailingPunctuation(String url) {
        if (url == null || url.isEmpty()) return "";
        int end = url.length();
        while (end > 0) {
            char c = url.charAt(end - 1);
            if (c == '.' || c == ',' || c == ';' || c == ':' || c == '!' || c == '\'' || c == '"' || c == '`') {
                end--;
            } else if (c == ')') {
                if (countChar(url, end, ')') > countChar(url, end, '(')) {
                    end--;
                } else {
                    break;
                }
            } else if (c == ']') {
                if (countChar(url, end, ']') > countChar(url, end, '[')) {
                    end--;
                } else {
                    break;
                }
            } else {
                break;
            }
        }
        return url.substring(0, end);
    }

    private static int countChar(String s, int endExclusive, char target) {
        int count = 0;
        for (int i = 0; i < endExclusive; i++) {
            if (s.charAt(i) == target) count++;
        }
        return count;
    }

    /**
     * If {@code url} is a {@code file://} URI, returns a clean human-usable path (preserving any
     * {@code #L...} line fragment); otherwise returns {@code null}.
     */
    public static String extractLocalFilePath(String url) {
        if (url == null) return null;
        if (!url.toLowerCase(Locale.ROOT).startsWith("file://")) return null;
        String rest = url.substring("file://".length());
        if (rest.toLowerCase(Locale.ROOT).startsWith("localhost/")) {
            rest = rest.substring("localhost".length());
        }
        int hashIdx = rest.indexOf('#');
        String rawPath = (hashIdx >= 0) ? rest.substring(0, hashIdx) : rest;
        String fragment = (hashIdx >= 0) ? rest.substring(hashIdx) : "";
        String decodedPath = rawPath;
        try {
            // URLDecoder turns '+' into space; protect literal '+' in file paths first.
            decodedPath = URLDecoder.decode(rawPath.replace("+", "%2B"), StandardCharsets.UTF_8.name());
        } catch (Exception ignored) {
            // Fall back to raw path if malformed percent-encoding.
        }
        return decodedPath.isEmpty() ? null : (decodedPath + fragment);
    }

}
