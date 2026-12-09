package com.workreport.agent.ui.chat;

import com.workreport.agent.ui.state.DeliveryCard;

import java.util.List;

// The surface a chat panel talks to: append messages, stream tokens, clear, dispose.
// `ChatTranscript` keeps this contract stable so the session panel never learns which renderer is
// behind it (new block renderer by default, the old HTML one behind -Dagent.ui.classic=true).
// 聊天面板面向的接口：追加消息、流式写入、清空、释放。
// `ChatTranscript` 保持不变，会话面板因此无需知道背后用的是块渲染还是旧的 HTML 渲染。
public interface TranscriptView {

    void addHint(String text);

    void addUserMessage(String text, List<String> attachmentNames);

    void appendAssistantToken(String delta);

    // The model's thinking process, streamed on its own channel. Renderers without a foldable
    // thinking row simply ignore it; the answer text never contains it.
    // 模型的思考过程，走独立通道；没有思考行的渲染器直接忽略，正文不含它。
    default void appendReasoningToken(String delta) {
    }

    void addToolLine(String text);

    // Tool / sub-agent progress with explicit state. `running` keeps the step group busy,
    // `failed` marks the group as failed; the one-argument form means "finished successfully".
    // 带状态的工具/子代理进度行：running 表示还在跑，failed 表示失败；单参版本等价于“已完成且成功”。
    default void addToolLine(String text, boolean running, boolean failed) {
        addToolLine(text);
    }

    // Structured lifecycle of one tool call, keyed by invocationId: the start event creates the
    // entry, progress/end events rewrite it. `state` is queued / awaiting_approval / running /
    // succeeded / failed / cancelled / not_executed / unknown. Renderers without a step model
    // fall back to plain lines.
    // 单次工具调用的结构化生命周期，按 invocationId 索引：开始事件创建，进度/结束事件改写。
    // 没有步骤模型的渲染器退化为普通行。
    default void beginTool(String key, String text) {
        addToolLine(text, true, false);
    }

    default void updateTool(String key, String text, String state) {
        boolean active = "queued".equals(state) || "awaiting_approval".equals(state) || "running".equals(state);
        addToolLine(text, active, "failed".equals(state) || "recovery_conflict".equals(state));
    }

    // The step group follows the session's own notion of "still executing": the panel knows how
    // many calls are open, the renderer only sees individual events.
    // 步骤组的“执行中”跟随会话的判断：面板知道还有几次调用未结束，渲染器只看到单条事件。
    default void setStepsRunning(boolean running) {
    }

    void addNotice(String text);

    // The delivery card for a finished turn: execution, verification, review and unresolved,
    // each stated from its own source. Renderers without a card host fall back to four lines,
    // so the dimensions never disappear just because the renderer is the classic one.
    // 一轮结束后的交付卡：执行、验证、审阅、未决各自陈述。没有卡片容器的渲染器退化为四行文字，
    // 维度不会因为换了渲染器就消失。
    default void showDelivery(DeliveryCard.Card card, String evidence) {
        for (DeliveryCard.Row row : List.of(card.execution(), card.verification(),
                card.review(), card.unresolved())) {
            addNotice(DeliveryView.lineText(row));
        }
        if (evidence != null && !evidence.isBlank()) {
            addNotice(evidence);
        }
    }

    // The ledger summary may arrive after the turn ended; updating in place keeps one delivery
    // card per turn instead of stacking a second one.
    // 账本摘要可能晚于本轮结束到达；原地更新保证一轮只有一张交付卡。
    default void updateDelivery(DeliveryCard.Card card, String evidence) {
    }

    void addErrorMessage(String text);

    void finishAssistant();

    // Mount an interactive row (the MCP confirmation card). Renderers without a component host
    // refuse it by returning false, so the caller can fall back to a modal dialog.
    // 挂一张可交互的行（MCP 确认卡片）。没有组件容器的渲染器返回 false，调用方据此退回弹窗。
    default boolean addCard(ChatRowView row) {
        return false;
    }

    void clear();

    void dispose();
}
