package com.tickforge.matching.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 账本状态增量 WAL：顺序追加 JSONL，写入后立即 force 到磁盘（先于下单 Future 完成），
 * 支持崩溃尾行截断、按检查点 seq 过滤重放和原子压缩重写。
 */
public final class LedgerWalWriter implements AutoCloseable {

    private final Path path;
    private final ObjectMapper objectMapper;
    private FileChannel channel;

    public LedgerWalWriter(Path path, ObjectMapper objectMapper) throws IOException {
        this.path = path.toAbsolutePath();
        this.objectMapper = objectMapper;
        if (this.path.getParent() != null) {
            Files.createDirectories(this.path.getParent());
        }
        truncateIncompleteTail();
        this.channel = openChannel();
    }

    private FileChannel openChannel() throws IOException {
        return FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    }

    /**
     * 序列化并同步刷盘后才返回，保证调用方后续完成的 Future 一定已持久化。
     */
    public synchronized void appendAndFlush(LedgerWalEntry entry) throws IOException {
        byte[] bytes = (objectMapper.writeValueAsString(entry) + "\n").getBytes(StandardCharsets.UTF_8);
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.hasRemaining()) {
            channel.write(buf);
        }
        channel.force(false);
    }

    public synchronized List<LedgerWalEntry> readAll() throws IOException {
        List<LedgerWalEntry> result = new ArrayList<>();
        if (!Files.exists(path)) {
            return result;
        }
        // 流式逐行读取 + 单行前瞻判断末尾，避免大 WAL 一次性全量载入内存
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            long lineNo = 0;
            String line = reader.readLine();
            while (line != null) {
                lineNo++;
                String next = reader.readLine();
                boolean isLastLine = next == null;
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    LedgerWalEntry parsed = parseEntryLine(trimmed, lineNo, isLastLine);
                    if (parsed != null) result.add(parsed);
                }
                line = next;
            }
        }
        result.sort(Comparator.comparingLong(LedgerWalEntry::seq));
        return result;
    }

    private LedgerWalEntry parseEntryLine(String trimmed, long lineNo, boolean isLastLine) throws IOException {
        try {
            JsonNode node = objectMapper.readTree(trimmed);
            if (node != null && node.isObject()) {
                // 旧版指令格式顶层含 journalSeq 字段：按 JSON 字段判断跳过，不做字符串子串误杀
                if (node.has("journalSeq")) {
                    return null;
                }
                if (node.hasNonNull("seq") && node.get("seq").isIntegralNumber()) {
                    // 直接从文本反序列化到 record，避免 readTree 的 DoubleNode 丢失 BigDecimal scale（如 17994.9800）
                    return objectMapper.readValue(trimmed, LedgerWalEntry.class);
                }
            }
            throw new IOException("非账本增量 WAL 格式");
        } catch (Exception e) {
            if (isLastLine) {
                return null; // 崩溃遗留尾部半行/残缺记录
            }
            throw new IOException("WAL 非末尾行损坏，拒绝静默忽略: line " + lineNo, e);
        }
    }

    /**
     * 仅保留 seq > checkpointSeq 的尾部记录并原子替换文件，防止 WAL 无限膨胀。
     */
    public synchronized void compactAfter(long checkpointSeq) throws IOException {
        List<LedgerWalEntry> remaining = readAll().stream().filter(e -> e.seq() > checkpointSeq).toList();
        channel.close();
        Path tmp = path.resolveSibling(path.getFileName() + ".compact.tmp");
        try (FileChannel out = FileChannel.open(tmp,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            for (LedgerWalEntry e : remaining) {
                byte[] bytes = (objectMapper.writeValueAsString(e) + "\n").getBytes(StandardCharsets.UTF_8);
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) out.write(buf);
            }
            out.force(false);
        }
        Files.move(tmp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        channel = openChannel();
    }

    public synchronized void truncateIncompleteTail() throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        // 反向分块定位最后一个换行符，只读取尾部残行，不整文件读入内存
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            long size = ch.size();
            if (size == 0) return;
            ByteBuffer lastByte = ByteBuffer.allocate(1);
            ch.position(size - 1);
            while (lastByte.hasRemaining()) {
                if (ch.read(lastByte) < 0) break;
            }
            if (lastByte.array()[0] == '\n') return;

            long lastNewlinePos = -1;
            long cursor = size;
            byte[] chunk = new byte[65_536];
            while (cursor > 0 && lastNewlinePos < 0) {
                int toRead = (int) Math.min(chunk.length, cursor);
                cursor -= toRead;
                ByteBuffer buf = ByteBuffer.wrap(chunk, 0, toRead);
                ch.position(cursor);
                while (buf.hasRemaining()) {
                    if (ch.read(buf) < 0) break;
                }
                for (int i = toRead - 1; i >= 0; i--) {
                    if (chunk[i] == '\n') {
                        lastNewlinePos = cursor + i;
                        break;
                    }
                }
            }
            long tailStart = lastNewlinePos + 1;
            int tailLen = (int) Math.min(Integer.MAX_VALUE, size - tailStart);
            if (tailLen <= 0) return;
            ByteBuffer tailBuf = ByteBuffer.allocate(tailLen);
            ch.position(tailStart);
            while (tailBuf.hasRemaining()) {
                if (ch.read(tailBuf) < 0) break;
            }
            String lastLine = new String(tailBuf.array(), 0, tailBuf.position(), StandardCharsets.UTF_8).trim();
            boolean completeJson = false;
            if (!lastLine.isEmpty()) {
                try {
                    JsonNode node = objectMapper.readTree(lastLine);
                    completeJson = node != null && node.isObject()
                            && (node.has("journalSeq") || (node.hasNonNull("seq") && node.get("seq").isIntegralNumber()));
                } catch (Exception e) {
                    completeJson = false; // 半行残句，走下方截断
                }
            }
            if (completeJson) {
                ch.position(size);
                ch.write(ByteBuffer.wrap(new byte[]{'\n'}));
            } else {
                ch.truncate(tailStart);
            }
            ch.force(false);
        }
    }

    public long maxSeqOnDisk() throws IOException {
        return readAll().stream().mapToLong(LedgerWalEntry::seq).max().orElse(0L);
    }

    @Override
    public synchronized void close() throws IOException {
        if (channel != null && channel.isOpen()) {
            channel.force(false);
            channel.close();
        }
    }
}
