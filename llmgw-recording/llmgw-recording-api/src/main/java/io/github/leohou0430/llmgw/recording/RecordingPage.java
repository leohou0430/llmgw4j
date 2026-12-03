package io.github.leohou0430.llmgw.recording;

/** 有界完整JSONL行页，nextOffset是原文件UTF-8字节偏移，不是字符数。 */
public record RecordingPage(String content, long nextOffset, boolean endOfFile) {
}
