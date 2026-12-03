package com.njydsz.agent.server.asynctask;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import com.njydsz.agent.domain.entity.AsyncTask;
import com.njydsz.agent.domain.model.ChatMessage;
import com.njydsz.agent.domain.model.ChatRequest;
import com.njydsz.agent.server.chat.TokenCostCalculator;
import com.njydsz.common.json.YdszJson;
import com.njydsz.common.locales.util.I18n;

/**
 * 批量对话异步任务执行器。
 *
 * <p>按配置批量向多用户/多会话发送消息并收集响应结果。
 * 适用于通知播报、定期报告推送等场景。
 *
 * <p>inputPayload 期望格式（JSON）：
 * <pre>{@code
 * {
 *   "conversations": [
 *     {"conversationId": "conv-001", "userId": "user-001"},
 *     {"conversationId": "conv-002", "userId": "user-002"}
 *   ],
 *   "systemPrompt": "系统提示词（可选）",
 *   "userMessage": "批量发送的消息内容",
 *   "model": "模型名称（可选）"
 * }
 * }</pre>
 *
 * @author ydsz-team
 * @since 26.09.23
 */
@Slf4j
@Component
public class BatchChatTaskExecutor implements AsyncTaskExecutor {

  /** 进度参数校验完成 */
  private static final int PROGRESS_PARAMS_READY = 5;

  /** Token 估算的字符数与 Token 比例（每 Token 约 4 字符） */
  private static final int CHARS_PER_TOKEN = 4;

  /** 错误消息截断最大长度 */
  private static final int ERROR_MESSAGE_MAX_LENGTH = 200;

  /** ChatRequest 默认温度 */
  private static final double DEFAULT_TEMPERATURE = 0.7;

  /** ChatRequest 默认最大 Token 数 */
  private static final int DEFAULT_MAX_TOKENS = 2048;

  private final TokenCostCalculator tokenCostCalculator;

  public BatchChatTaskExecutor(TokenCostCalculator tokenCostCalculator) {
    this.tokenCostCalculator = tokenCostCalculator;
  }

  @Override
  public String supportedType() {
    return "BATCH_CHAT";
  }

  @Override
  public void execute(AsyncTask task, Consumer<Integer> progressConsumer) {
    log.info("[AsyncTask:BATCH_CHAT] 开始执行: taskId={}", task.getId());
    consumeProgress(progressConsumer, PROGRESS_PARAMS_READY);

    try {
      Map<String, Object> params = parseInputPayload(task.getInputPayload());
      List<Map<String, Object>> conversations = getListParam(params, "conversations");
      String userMessage = getStringParam(params, "userMessage");
      String systemPrompt = getStringParam(params, "systemPrompt");
      String model = getStringParam(params, "model", "gpt-4o-mini");

      if (conversations == null || conversations.isEmpty()) {
        task.fail(I18n.message("agent.error.batchchat.conversations.required"));
        return;
      }
      if (userMessage == null || userMessage.isBlank()) {
        task.fail(I18n.message("agent.error.batchchat.usermessage.required"));
        return;
      }

      int total = conversations.size();
      int successCount = 0;
      int failCount = 0;
      long totalEstimatedTokens = 0;

      log.info("[AsyncTask:BATCH_CHAT] 开始批量处理: total={}", total);

      for (int i = 0; i < conversations.size(); i++) {
        Map<String, Object> conv = conversations.get(i);
        String conversationId = conv.get("conversationId") != null
            ? conv.get("conversationId").toString() : null;
        try {
          // 构建本轮请求
          ChatRequest request = buildChatRequest(userMessage, systemPrompt, model);

          // LLM 调用尚未接入（需注入 ChatService）：此处不得计入成功，避免上游误判批量已生效
          totalEstimatedTokens += tokenCostCalculator != null
              ? tokenCostCalculator.estimateBeforeCall(request).getEstimatedTotalTokens()
              : userMessage.length() / CHARS_PER_TOKEN;
          failCount++;
          log.warn(
              "[AsyncTask:BATCH_CHAT] 会话 {} 未执行：LLM 调用未接入 ChatService",
              conversationId);
        } catch (Exception e) {
          failCount++;
          log.warn("[AsyncTask:BATCH_CHAT] 会话 {} 处理失败: {}", conversationId, e.getMessage());
        }

        // 回传进度
        int progress = (int) ((i + 1) * 100.0 / total);
        if (progress > 100) {
          progress = 100;
        }
        consumeProgress(progressConsumer, progress);
      }

      task.succeed(YdszJson.toJson(Map.of(
          "total", total,
          "successCount", successCount,
          "failCount", failCount,
          "totalEstimatedTokens", totalEstimatedTokens,
          "llmCallWired", false)));

      log.info("[AsyncTask:BATCH_CHAT] 执行完成: taskId={}, total={}, success={}, fail={}",
          task.getId(), total, successCount, failCount);
    } catch (Exception e) {
      log.error("[AsyncTask:BATCH_CHAT] 执行失败: taskId={}, error={}", task.getId(), e.getMessage(), e);
      task.fail(I18n.message("agent.error.batchchat.failed", new Object[]{truncate(e.getMessage(), ERROR_MESSAGE_MAX_LENGTH)}));
    }
  }

  private ChatRequest buildChatRequest(String userMessage, String systemPrompt, String model) {
    List<ChatMessage> messages = new ArrayList<>();
    if (systemPrompt != null && !systemPrompt.isBlank()) {
      messages.add(ChatMessage.system(systemPrompt));
    }
    messages.add(ChatMessage.user(userMessage, null));

    return ChatRequest.builder()
        .model(model)
        .messages(messages)
        .temperature(DEFAULT_TEMPERATURE)
        .maxTokens(DEFAULT_MAX_TOKENS)
        .build();
  }

  private Map<String, Object> parseInputPayload(String payload) {
    if (payload == null || payload.isBlank()) {
      return Map.of();
    }
    try {
      Map<String, Object> result = YdszJson.parseMap(payload);
      return result != null ? result : Map.of();
    } catch (Exception e) {
      log.warn("[AsyncTask:BATCH_CHAT] 解析输入 JSON 失败: {}", e.getMessage());
      return Map.of();
    }
  }

  // YDIZ-WARN-001 允许保留：泛型擦除，强制类型转换编译期无法验证
  @SuppressWarnings("unchecked")
  private List<Map<String, Object>> getListParam(Map<String, Object> params, String key) {
    Object value = params.get(key);
    if (value instanceof List<?> list) {
      return (List<Map<String, Object>>) value;
    }
    return null;
  }

  private String getStringParam(Map<String, Object> params, String key) {
    return getStringParam(params, key, null);
  }

  private String getStringParam(Map<String, Object> params, String key, String defaultValue) {
    Object value = params.get(key);
    if (value == null) {
      return defaultValue;
    }
    String str = value.toString().trim();
    return str.isEmpty() ? defaultValue : str;
  }

  private void consumeProgress(Consumer<Integer> progressConsumer, int percent) {
    if (progressConsumer != null) {
      progressConsumer.accept(percent);
    }
  }

  private static String truncate(String str, int maxLength) {
    if (str == null) {
      return "null";
    }
    return str.length() > maxLength ? str.substring(0, maxLength) + "..." : str;
  }
}
