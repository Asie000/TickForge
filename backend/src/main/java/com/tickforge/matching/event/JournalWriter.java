package com.tickforge.matching.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 顺序追加 JSONL WAL 日志，供崩溃重启时重放恢复内存订单簿与账本。
 * 注意：append 与 readAll 不可并发调用；重放完成后恢复单线程追加写。
 */
public final class JournalWriter implements Closeable {

    private final Path journalPath;
    private final ObjectMapper objectMapper;
    private BufferedWriter writer;

    public JournalWriter(Path journalPath, ObjectMapper objectMapper) throws IOException {
        this.journalPath = journalPath.toAbsolutePath();
        this.objectMapper = objectMapper;
        if (this.journalPath.getParent() != null) {
            Files.createDirectories(this.journalPath.getParent());
        }
        this.writer = Files.newBufferedWriter(
                this.journalPath,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND
        );
    }

    public void append(JournalEntry entry, boolean flushNow) throws IOException {
        writer.write(objectMapper.writeValueAsString(entry));
        writer.newLine();
        if (flushNow) {
            writer.flush();
        }
    }

    /**
     * 读取全部 WAL。仅允许跳过物理末尾的半行/损坏尾行（断电截断场景）；
     * 中间行损坏说明日志文件非尾部受损，直接抛异常拒绝静默错账。
     */
    public List<JournalEntry> readAll() throws IOException {
        List<JournalEntry> entries = new ArrayList<>();
        if (!Files.exists(journalPath)) {
            return entries;
        }
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(journalPath, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        }

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            try {
                entries.add(objectMapper.readValue(line, JournalEntry.class));
            } catch (JsonProcessingException ex) {
                boolean isLastNonBlankLine = true;
                for (int j = i + 1; j < lines.size(); j++) {
                    if (!lines.get(j).isBlank()) {
                        isLastNonBlankLine = false;
                        break;
                    }
                }
                if (isLastNonBlankLine) {
                    break;
                }
                throw new IOException("Corrupted non-tail journal line " + (i + 1) + ": " + line, ex);
            }
        }
        return entries;
    }

    /**
     * 在打开追加流之前调用：截断尾部半行，避免新日志拼到半行后面形成永久坏行。
     */
    public static void truncateIncompleteTail(Path journalPath, ObjectMapper objectMapper) throws IOException {
        if (!Files.exists(journalPath)) {
            return;
        }
        byte[] bytes = Files.readAllBytes(journalPath);
        if (bytes.length == 0 || bytes[bytes.length - 1] == '\n') {
            return; // 空文件或末行已完整换行结束
        }
        int lastNewline = -1;
        for (int i = bytes.length - 2; i >= 0; i--) {
            if (bytes[i] == '\n') {
                lastNewline = i;
                break;
            }
        }
        String lastLine = new String(bytes, lastNewline + 1, bytes.length - lastNewline - 1, StandardCharsets.UTF_8);
        if (!lastLine.isBlank()) {
            try {
                objectMapper.readValue(lastLine, JournalEntry.class);
                // 末行 JSON 完整但缺少换行符：补写换行，防止下一条 JSON 粘连
                try (var channel = Files.newByteChannel(
                        journalPath, StandardOpenOption.APPEND)) {
                    channel.write(java.nio.ByteBuffer.wrap(new byte[]{'\n'}));
                }
                return;
            } catch (JsonProcessingException ignored) {
                // 半行：落到上一个换行符之后截断
            }
        }
        try (var channel = Files.newByteChannel(
                journalPath, StandardOpenOption.WRITE)) {
            channel.truncate(lastNewline + 1L);
        }
    }

    @Override
    public void close() throws IOException {
        if (writer != null) {
            writer.flush();
            writer.close();
            writer = null;
        }
    }
}
