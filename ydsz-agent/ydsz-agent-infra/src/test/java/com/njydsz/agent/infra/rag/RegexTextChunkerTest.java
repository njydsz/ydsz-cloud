package com.njydsz.agent.infra.rag;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.njydsz.agent.domain.rag.TextChunk;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RegexTextChunker} 分块行为测试（纯逻辑，不依赖向量库）。
 *
 * @author ydsz-team
 * @since 26.12.01
 */
@DisplayName("RegexTextChunker：正则分隔符分块")
class RegexTextChunkerTest {

  @Test
  @DisplayName("空白文本返回空列表")
  void should_return_empty_for_blank() {
    RegexTextChunker chunker = new RegexTextChunker(500, 50, "\\n#{1,3}\\s");

    assertThat(chunker.chunk(null, "doc-1")).isEmpty();
    assertThat(chunker.chunk("   ", "doc-1")).isEmpty();
  }

  @Test
  @DisplayName("按 Markdown 标题切分，索引递增、元信息正确")
  void should_split_by_heading() {
    String text = "# 第一章\n正文一。\n## 小节\n正文二。";
    RegexTextChunker chunker = new RegexTextChunker(500, 0, "\\n#{1,3}\\s");

    List<TextChunk> chunks = chunker.chunk(text, "doc-1", "标题", "wiki");

    assertThat(chunks).isNotEmpty();
    assertThat(chunks.get(0).getChunkIndex()).isZero();
    assertThat(chunks.get(chunks.size() - 1).getChunkIndex()).isEqualTo(chunks.size() - 1);
    assertThat(chunks).allSatisfy(chunk -> {
      assertThat(chunk.getDocumentId()).isEqualTo("doc-1");
      assertThat(chunk.getDocumentTitle()).isEqualTo("标题");
      assertThat(chunk.getSource()).isEqualTo("wiki");
      assertThat(chunk.getMetadata()).containsEntry("chunkType", "regex");
    });
  }

  @Test
  @DisplayName("无分隔符时整体成一块；超大段落被细分")
  void should_handle_no_separator_and_oversized() {
    RegexTextChunker chunker = new RegexTextChunker(500, 0, "\\n#{1,6}\\s");

    List<TextChunk> single = chunker.chunk("整段文本没有分隔符", "doc-2");
    assertThat(single).hasSize(1);

    String big = "x".repeat(1200);
    List<TextChunk> split = chunker.chunk(big, "doc-3");
    assertThat(split.size()).isGreaterThan(1);
  }

  @Test
  @DisplayName("构造参数兜底：chunkSize<=100 用默认值，负 overlap 夹到合法区间")
  void should_fallback_constructor_args() {
    RegexTextChunker small = new RegexTextChunker(50, -1, null);
    RegexTextChunker normal = new RegexTextChunker(500, 50, null);

    // 默认 chunkSize=500：1200 字应被切成多块
    assertThat(small.chunk("y".repeat(1200), "doc-4")).hasSizeGreaterThan(1);
    // overlap 负值会被夹到 [0, chunkSize/2]
    assertThat(normal.chunk("# A\n内容", "doc-5")).isNotEmpty();
  }
}
