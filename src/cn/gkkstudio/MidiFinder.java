package cn.gkkstudio;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 先在网上找现成的 MIDI（bitmidi.com），找不到再自己转。
 *
 * 思路：读音频里的「作者 / 标题」标签 → 搜 bitmidi → 按标题词和作者首字母缩写打分 →
 * 让用户从候选里挑一条（或自动取最像的）→ 下载 .mid。
 * 现成的编曲 MIDI 是人工做的，比任何转写都更"一耳朵认得出"。
 */
final class MidiFinder {

    private static final String SITE = "https://bitmidi.com";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36";

    /** 搜索结果里的一条（界面用它弹选择框）。 */
    record Hit(String slug, String title, int score) {
        @Override
        public String toString() {
            return this.title + "（匹配度 " + this.score + "）";
        }
    }

    private MidiFinder() {
    }

    /** 读音频标签并搜索，返回按匹配度排序的候选（最多 8 条）。 */
    static List<Hit> search(Path ffmpeg, Path audio, Consumer<String> log) {
        List<Hit> collected = new ArrayList<>();
        Set<String> seenSlug = new LinkedHashSet<>();
        try {
            String artist = "";
            String title = "";
            for (String[] pair : tags(ffmpeg, audio)) {
                String key = pair[0].toLowerCase(Locale.ROOT);
                if (key.contains("artist") || key.contains("performer")) {
                    if (artist.isBlank()) {
                        artist = pair[1];
                    }
                } else if (key.contains("title")) {
                    title = pair[1];
                }
            }
            if (title.isBlank()) {
                title = stem(audio.getFileName().toString());
            }
            log.accept("网上查找：作者「" + artist + "」标题「" + title + "」");

            List<String> queries = new ArrayList<>();
            String combined = (artist.isBlank() ? "" : artist + " ") + title;
            queries.add(combined.trim());
            if (!artist.isBlank()) {
                queries.add(title + " " + artist);
            }
            queries.add(title);
            queries.add(stem(audio.getFileName().toString()));

            Set<String> tried = new LinkedHashSet<>();
            for (String query : queries) {
                if (query.isBlank() || !tried.add(query)) {
                    continue;
                }
                List<Hit> candidates = searchPage(query, title, artist);
                if (candidates.isEmpty()) {
                    log.accept("  搜「" + query + "」没有结果");
                    continue;
                }
                log.accept("  搜「" + query + "」得到 " + candidates.size() + " 条");
                for (Hit candidate : candidates) {
                    if (seenSlug.add(candidate.slug())) {
                        collected.add(candidate);
                    }
                }
            }
        } catch (Exception error) {
            log.accept("网上查找失败：" + error.getMessage());
        }
        collected.sort((left, right) -> Integer.compare(right.score(), left.score()));
        return collected.size() > 8 ? new ArrayList<>(collected.subList(0, 8)) : collected;
    }

    /** 自动模式：依次尝试候选，第一个下成功就用。 */
    static Path find(Path ffmpeg, Path audio, Path output, Consumer<String> log) {
        for (Hit hit : search(ffmpeg, audio, log)) {
            Path midi = download(hit, output, audio, log);
            if (midi != null) {
                return midi;
            }
        }
        return null;
    }

    /** 按用户输入的关键词直接搜（歌名 / 作者都行）。 */
    static List<Hit> searchQuery(Path ffmpeg, String query, Consumer<String> log) {
        List<Hit> collected = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        String cleaned = query == null ? "" : query.trim();
        if (cleaned.isEmpty()) {
            return collected;
        }
        log.accept("搜索：「" + cleaned + "」");
        for (Hit hit : searchPageLoose(cleaned)) {
            if (seen.add(hit.slug())) {
                collected.add(hit);
            }
        }
        collected.sort((left, right) -> Integer.compare(right.score(), left.score()));
        return collected.size() > 20 ? new ArrayList<>(collected.subList(0, 20)) : collected;
    }

    /** 从音频文件里猜一个搜索词（作者 + 标题）。 */
    static String queryFromFile(Path ffmpeg, Path audio) {
        String artist = "";
        String title = "";
        for (String[] pair : tags(ffmpeg, audio)) {
            String key = pair[0].toLowerCase(Locale.ROOT);
            if ((key.contains("artist") || key.contains("performer")) && artist.isBlank()) {
                artist = pair[1];
            } else if (key.contains("title")) {
                title = pair[1];
            }
        }
        if (title.isBlank()) {
            title = stem(audio.getFileName().toString());
        }
        String combined = (artist.isBlank() ? "" : artist + " ") + title;
        return combined.trim();
    }

    /** 读 ffmpeg 打印的 metadata。 */
    private static List<String[]> tags(Path ffmpeg, Path audio) {
        List<String[]> tags = new ArrayList<>();
        if (ffmpeg == null || !Files.isRegularFile(ffmpeg)) {
            return tags;
        }
        try {
            Process process = new ProcessBuilder(ffmpeg.toString(), "-hide_banner", "-i",
                    audio.toAbsolutePath().toString())
                    .redirectErrorStream(true).start();
            String text = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            process.waitFor();
            boolean inMetadata = false;
            for (String line : text.split("\r?\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("Metadata:")) {
                    inMetadata = true;
                    continue;
                }
                if (!inMetadata) {
                    continue;
                }
                if (trimmed.startsWith("Duration") || trimmed.startsWith("Stream") || trimmed.isEmpty()) {
                    inMetadata = false;
                    continue;
                }
                int colon = trimmed.indexOf(':');
                if (colon > 0) {
                    tags.add(new String[]{trimmed.substring(0, colon).trim(),
                            trimmed.substring(colon + 1).trim()});
                }
            }
        } catch (Exception ignored) {
            // 读不到标签就算了
        }
        return tags;
    }

    /** 关键词搜索：命中查询词就给分，不因为标题长而倒扣。 */
    private static List<Hit> searchPageLoose(String query) {
        List<Hit> list = new ArrayList<>();
        try {
            String url = SITE + "/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
            String html = get(url);
            Pattern pattern = Pattern.compile("href=\"/([a-z0-9\\-]+-mid)\"\\s+title=\"([^\"]+)\"");
            Matcher matcher = pattern.matcher(html);
            Set<String> seen = new LinkedHashSet<>();
            String compactQuery = normalize(query).replace(" ", "");
            while (matcher.find()) {
                String slug = matcher.group(1);
                String candidateTitle = matcher.group(2);
                if (!seen.add(slug)) {
                    continue;
                }
                String haystack = " " + normalize(candidateTitle) + " ";
                int value = 0;
                for (String word : normalize(query).split(" ")) {
                    if (word.length() >= 2 && haystack.contains(word)) {
                        value += 10;
                    }
                }
                if (value == 0) {
                    continue;
                }
                String compactTitle = haystack.replace(" ", "");
                if (!compactQuery.isEmpty() && compactTitle.contains(compactQuery)) {
                    value += 5;
                }
                list.add(new Hit(slug, candidateTitle, value));
            }
        } catch (Exception ignored) {
            // 网络问题：返回空
        }
        return list;
    }

    /** 搜一页 bitmidi，解析出候选。 */
    private static List<Hit> searchPage(String query, String title, String artist) {
        List<Hit> list = new ArrayList<>();
        try {
            String url = SITE + "/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
            String html = get(url);
            Pattern pattern = Pattern.compile("href=\"/([a-z0-9\\-]+-mid)\"\\s+title=\"([^\"]+)\"");
            Matcher matcher = pattern.matcher(html);
            Set<String> seen = new LinkedHashSet<>();
            while (matcher.find()) {
                String slug = matcher.group(1);
                String candidateTitle = matcher.group(2);
                if (!seen.add(slug)) {
                    continue;
                }
                int value = score(title, artist, candidateTitle);
                if (value >= 10) {
                    list.add(new Hit(slug, candidateTitle, value));
                }
            }
        } catch (Exception ignored) {
            // 网络问题：返回空
        }
        return list;
    }

    /** 名字匹配度：标题词必须命中；作者首字母缩写（EWF）命中加分最多。 */
    private static int score(String title, String artist, String candidateTitle) {
        String haystack = " " + normalize(candidateTitle) + " ";
        String compact = haystack.replace(" ", "");
        int score = 0;

        int titleHits = 0;
        int titleWords = 0;
        for (String word : normalize(title).split(" ")) {
            if (word.length() < 3) {
                continue;
            }
            titleWords++;
            if (haystack.contains(word)) {
                titleHits++;
                score += 10;
            }
        }
        if (titleWords > 0 && titleHits == 0) {
            return 0;  // 标题一个词都没命中，肯定不是这首
        }

        StringBuilder initials = new StringBuilder();
        for (String word : normalize(artist).split(" ")) {
            if (!word.isBlank()) {
                initials.append(word.charAt(0));
            }
        }
        if (initials.length() >= 2 && compact.contains(initials.toString())) {
            score += 20;
        }
        for (String word : normalize(artist).split(" ")) {
            if (word.length() >= 4 && haystack.contains(word)) {
                score += 6;
            }
        }

        int extra = haystack.trim().split(" ").length - titleWords;
        if (extra > 0) {
            score -= extra * 3;
        }
        return Math.max(0, score);
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9\\u4e00-\\u9fa5]+", " ")
                .trim();
    }

    private static String stem(String name) {
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        return base.replace('_', ' ').trim();
    }

    /** 打开详情页找 /uploads/xxx.mid 并下载。 */
    static Path download(Hit hit, Path output, Path audio, Consumer<String> log) {
        try {
            log.accept("    下载：" + hit.title());
            String html = get(SITE + "/" + hit.slug());
            Matcher matcher = Pattern.compile("href=\"(/uploads/\\d+\\.mid)\"").matcher(html);
            if (!matcher.find()) {
                log.accept("      这条没有下载链接");
                return null;
            }
            byte[] data = bytes(SITE + matcher.group(1));
            if (data == null || data.length < 1024
                    || !new String(data, 0, 4, StandardCharsets.ISO_8859_1).equals("MThd")) {
                log.accept("      下载到的不是有效 MIDI");
                return null;
            }
            Files.createDirectories(output);
            Path target = output.resolve(stem(audio.getFileName().toString()) + "_网络版.mid");
            Files.write(target, data);
            log.accept("      已保存：" + target.getFileName() + "（" + (data.length / 1024) + " KB）");
            return target;
        } catch (Exception error) {
            log.accept("      下载失败：" + error.getMessage());
            return null;
        }
    }

    private static String get(String url) throws Exception {
        byte[] data = bytes(url);
        return data == null ? "" : new String(data, StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
        connection.setRequestProperty("User-Agent", USER_AGENT);
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(15000);
        connection.setInstanceFollowRedirects(true);
        if (connection.getResponseCode() >= 400) {
            return null;
        }
        try (InputStream input = connection.getInputStream();
             ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[8192];
            int read;
            while ((read = input.read(chunk)) > 0) {
                buffer.write(chunk, 0, read);
                if (buffer.size() > 8 * 1024 * 1024) {
                    break;
                }
            }
            return buffer.toByteArray();
        } finally {
            connection.disconnect();
        }
    }
}
