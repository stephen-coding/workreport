package com.workreport.agent.ui.state;

// Whether the transcript is allowed to follow the newest content.
// 对话区是否允许跟随最新内容。
//
// Following is a decision the user makes by scrolling, not something the layout may infer: a
// viewport that happens to be at the bottom after a layout pass is not a request to keep it
// there. The generation counter exists because a batch is measured now and scrolled later; if
// the user scrolls in between, the batch must not move their view.
// 是否跟随由用户的滚动决定，布局不能替用户表态：一次布局碰巧落在底部不等于要求继续贴底。
// 世代计数器存在的原因是一批内容现在测量、稍后才滚动；期间用户滚动了，这批就不许再动视图。
public final class ScrollFollow {

    // Distance from the bottom (logical units) that still counts as reading the tail.
    // 距离底部多少逻辑单位以内仍算在尾部阅读。
    public static final int SLACK = 24;

    private boolean following = true;
    private int generation;
    private int pending;

    public boolean following() {
        return following;
    }

    public int generation() {
        return generation;
    }

    // How many messages or steps arrived while the user was reading history. Tokens never count:
    // a single answer is one piece of news, not a thousand.
    // 用户在读历史期间到达的消息/步骤数。token 从不计数：一段回答是「一条新内容」，不是一千条。
    public int pending() {
        return pending;
    }

    // A scroll the user caused: wheel, scrollbar drag, PageUp/Home, text selection, keyboard
    // reading. Landing within the slack means they came back to the tail; anything else pauses
    // following.
    // 用户自己产生的滚动（滚轮、拖动滚动条、PageUp/Home、选择正文、键盘阅读）。
    // 落回底部附近视为回到尾部，其余一律暂停跟随。
    public void userScroll(int distanceFromBottom) {
        generation++;
        if (distanceFromBottom <= SLACK) {
            following = true;
            pending = 0;
        } else {
            following = false;
        }
    }

    // The explicit "back to latest" action; also used after a full rebuild of the transcript.
    // 明确的「回到最新」动作；整篇重建后也用它复位。
    public void resume() {
        following = true;
        pending = 0;
    }

    // New content arrived. It is news only while the user reads history; counting it while
    // following would keep a badge alive that nobody needs.
    // 新内容到达。只有用户在读历史时才算「新内容」；跟随期间计数只会留下没人需要的角标。
    public void newContent(int units) {
        if (!following && units > 0) {
            pending += units;
        }
    }

    // Captured when a batch is scheduled, verified again right before the actual scroll.
    // 调度一批时记下世代，真正滚动前再核对一次。
    public int mark() {
        return generation;
    }

    // May this batch scroll to the bottom? False when the user scrolled after the mark, when
    // following is already off, or when the viewport is no longer near the tail.
    // 这一批可以贴底吗？用户在标记之后滚动过、跟随已关闭、视口已不在尾部附近，都返回 false。
    public boolean settle(int markedGeneration, int distanceFromBottom) {
        if (markedGeneration != generation || !following) {
            return false;
        }
        if (distanceFromBottom > SLACK) {
            // The tail moved away without a user gesture; stop following, but do not pretend the
            // user asked for it, and do not count this batch as news.
            // 尾巴在没有用户手势的情况下被挪远：停止跟随，但不假装是用户要求的，也不算一批新内容。
            following = false;
            return false;
        }
        return true;
    }

    // A different conversation starts: follow again, forget the old badge and old marks.
    // 换到另一个会话：重新跟随，忘掉旧角标与旧标记。
    public void reset() {
        following = true;
        pending = 0;
        generation++;
    }
}
